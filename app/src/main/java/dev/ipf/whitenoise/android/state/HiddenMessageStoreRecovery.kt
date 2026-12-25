package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import dev.ipf.whitenoise.android.media.isAuthenticationFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.GeneralSecurityException
import java.util.WeakHashMap

/**
 * Delays between rereads of an unreadable hidden-message store, doubling to a 30-second cap. Once the list runs out
 * the retry keeps the last delay while a reader is mounted, and otherwise stops until the next read fails or opens.
 */
internal val HIDDEN_MESSAGE_STORE_RETRY_DELAYS_MILLIS = listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L)

/** Raised by a reader that cannot answer without the hide list, so its existing failure path withholds content. */
internal class HiddenMessageStoreUnavailableException : IllegalStateException("hidden-message store is unreadable")

/** The conversations whose hide list could not be read, the retry that rereads them, and who waits for it. */
internal class HiddenMessageStoreRecovery {
    val pendingKeys = mutableSetOf<String>()
    var job: Job? = null
    var publishNow: Job? = null
    var mountedReaders = 0
    val revision = mutableIntStateOf(0)

    /** True once the store's key is known to be lost, or a whole round of rereads failed, until a reread succeeds. */
    val needsAttention = mutableStateOf(false)

    /** The conversations whose last publication withheld rows because the hide list could not be read. */
    val withheldTimelines = mutableStateOf(emptySet<String>())
}

private val hiddenMessageStoreRecoveries = WeakHashMap<WhiteNoiseAppState, HiddenMessageStoreRecovery>()

/** This app state's recovery record, created on first use. */
internal fun WhiteNoiseAppState.hiddenMessageStoreRecovery(): HiddenMessageStoreRecovery =
    synchronized(hiddenMessageStoreRecoveries) {
        hiddenMessageStoreRecoveries.getOrPut(this) { HiddenMessageStoreRecovery() }
    }

/**
 * Notes that the hide list for [key] could not be read and starts the retry when none is running (#5909).
 *
 * Readers fail closed meanwhile: they withhold the conversation's rows and results, and alert without content,
 * instead of reading the failure as "nothing hidden". A failed read never writes the store, so the person's hide
 * list is kept, not lost.
 * Once a reread succeeds, the retry fills the observable hide-list cache, which wakes every reader that saw the key
 * missing, advances [hiddenMessageStoreRecoveryRevision] for readers that recheck on it, and republishes the mounted
 * timelines of the recovered conversations. A store that does not open again is reported through
 * [hiddenMessageStoreNeedsAttention], where the person can choose [clearUnreadableHiddenMessageStore].
 */
internal fun WhiteNoiseAppState.scheduleHiddenMessageStoreRecovery(key: String) {
    val recovery = hiddenMessageStoreRecovery()
    synchronized(recovery) {
        recovery.pendingKeys += key
        if (recovery.job?.isActive != true) {
            recovery.job = mutationsScope.launch { rereadHiddenMessageStore(recovery) }
        }
    }
}

/**
 * Called when a read of [key] succeeded straight from the store. A key still waiting on the retry publishes at once,
 * so a reader that opens the store after the retry stopped, or between its rereads, recovers every other reader too.
 */
internal fun WhiteNoiseAppState.noteHiddenMessageStoreReadable(key: String) {
    val recovery = synchronized(hiddenMessageStoreRecoveries) { hiddenMessageStoreRecoveries[this] } ?: return
    synchronized(recovery) {
        if (key !in recovery.pendingKeys || recovery.publishNow?.isActive == true) return
        recovery.publishNow = mutationsScope.launch { rereadPending(recovery) }
    }
}

/** Advances each time a recovery publishes hide lists. Readers that drop content while unreadable recheck on it. */
internal val WhiteNoiseAppState.hiddenMessageStoreRecoveryRevision: Int
    get() = hiddenMessageStoreRecovery().revision.intValue

/**
 * Keeps the retry running for as long as the calling screen is composed, and returns the recovery revision so the
 * screen can recheck what it dropped once the store opens. A conversation counts as mounted on its own.
 */
@Composable
internal fun rememberHiddenMessageStoreRecoveryRevision(appState: WhiteNoiseAppState): Int {
    DisposableEffect(appState) {
        val recovery = appState.hiddenMessageStoreRecovery()
        synchronized(recovery) { recovery.mountedReaders++ }
        onDispose { synchronized(recovery) { recovery.mountedReaders-- } }
    }
    return appState.hiddenMessageStoreRecoveryRevision
}

/**
 * Rereads the pending keys with a doubling, capped delay. After the first round of delays the retry continues only
 * while a reader is mounted, so a store that stays unreadable costs nothing once nothing shows its content. Deciding
 * to stop and clearing the running job are one locked step, so a key noted after that decision starts a new retry.
 */
private suspend fun WhiteNoiseAppState.rereadHiddenMessageStore(recovery: HiddenMessageStoreRecovery) {
    val self = currentCoroutineContext()[Job]
    var attempt = 0
    while (true) {
        delay(hiddenMessageStoreRetryDelayMillis(attempt))
        attempt++
        val failure = rereadPending(recovery)
        val budgetSpent = attempt >= HIDDEN_MESSAGE_STORE_RETRY_DELAYS_MILLIS.size
        if (failure != null && (budgetSpent || failure.isAuthenticationFailure())) {
            withContext(Dispatchers.Main.immediate) { recovery.needsAttention.value = true }
        }
        synchronized(recovery) {
            val keepGoing = recovery.pendingKeys.isNotEmpty() && (!budgetSpent || hasMountedHideListReader(recovery))
            if (!keepGoing) {
                if (recovery.job === self) recovery.job = null
                return
            }
        }
    }
}

/** The wait before reread number [attempt], counted from zero, holding at the last delay once the list runs out. */
private fun hiddenMessageStoreRetryDelayMillis(attempt: Int): Long =
    HIDDEN_MESSAGE_STORE_RETRY_DELAYS_MILLIS.getOrElse(attempt) { HIDDEN_MESSAGE_STORE_RETRY_DELAYS_MILLIS.last() }

/**
 * Publishes every pending key if the store opens now, then wakes the readers that wait on a recovery. Returns the
 * failure that kept the store shut, or null when nothing is pending any more.
 */
internal suspend fun WhiteNoiseAppState.rereadPending(recovery: HiddenMessageStoreRecovery): GeneralSecurityException? {
    val keys = synchronized(recovery) { recovery.pendingKeys.toSet() }
    if (keys.isEmpty()) return null
    try {
        publishRecoveredHideLists(keys)
    } catch (failure: GeneralSecurityException) {
        return failure
    }
    synchronized(recovery) { recovery.pendingKeys -= keys }
    withContext(Dispatchers.Main.immediate) {
        recovery.needsAttention.value = false
        recovery.withheldTimelines.value -= keys
        recovery.revision.intValue++
    }
    republishMountedTimelines(keys)
    return null
}

/**
 * True while a screen that rechecks on recovery is composed, or a conversation waiting on a pending key is open.
 * The caller holds the lock on [recovery].
 */
private fun WhiteNoiseAppState.hasMountedHideListReader(recovery: HiddenMessageStoreRecovery): Boolean =
    recovery.mountedReaders > 0 ||
        conversationControllers.snapshot().any {
            MessageHidePreferences.preferenceKey(it.conversationAccountRef, it.group.groupIdHex) in recovery.pendingKeys
        }

/**
 * Reads [keys] once more and stores each list in the observable cache unless a hide made meanwhile already did,
 * throwing when the store does not open. Holding the mutation lock keeps a concurrent hide from being overwritten
 * by an older read.
 */
private suspend fun WhiteNoiseAppState.publishRecoveredHideLists(keys: Set<String>) =
    hiddenMessageMutationMutex.withLock {
        val lists = withContext(Dispatchers.IO) { hiddenMessagesStore.openHiddenIds(keys) }
        lists.forEach { (key, ids) -> hiddenMessageIdsByAccountGroup.getOrPut(key) { mutableStateOf(ids) } }
    }

/** Republishes every mounted conversation whose hide list just became readable, so a quiet chat recovers too. */
private suspend fun WhiteNoiseAppState.republishMountedTimelines(keys: Set<String>) {
    withContext(Dispatchers.Main.immediate) {
        conversationControllers
            .snapshot()
            .filter { MessageHidePreferences.preferenceKey(it.conversationAccountRef, it.group.groupIdHex) in keys }
            .forEach { it.publishTimelineFromIndexes() }
    }
}

/** The hide list for one conversation, or [HiddenMessageStoreUnavailableException] while the store is unreadable. */
internal fun WhiteNoiseAppState.requireHiddenMessageIdsInGroup(
    accountRef: String?,
    groupIdHex: String,
): Set<String> = hiddenMessageIdsInGroupOrNull(accountRef, groupIdHex) ?: throw HiddenMessageStoreUnavailableException()
