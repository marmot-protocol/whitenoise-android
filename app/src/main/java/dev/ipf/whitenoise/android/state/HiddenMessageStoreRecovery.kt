package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.WeakHashMap

/**
 * Delays between rereads of an unreadable hidden-message store, doubling to a 30-second cap. The retry stops when
 * the list runs out, and the next read that fails starts it again.
 */
internal val HIDDEN_MESSAGE_STORE_RETRY_DELAYS_MILLIS = listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L)

/** Raised by a reader that cannot answer without the hide list, so its existing failure path withholds content. */
internal class HiddenMessageStoreUnavailableException : IllegalStateException("hidden-message store is unreadable")

/** The conversations whose hide list could not be read, and the retry that rereads them. */
private class HiddenMessageStoreRecovery {
    val pendingKeys = mutableSetOf<String>()
    var job: Job? = null
}

private val hiddenMessageStoreRecoveries = WeakHashMap<WhiteNoiseAppState, HiddenMessageStoreRecovery>()

/**
 * Notes that the hide list for [key] could not be read and starts the bounded retry when none is running (#5909).
 *
 * Readers fail closed meanwhile: they withhold the conversation's rows, results and alerts instead of reading the
 * failure as "nothing hidden". A failed read never writes the store, so the person's hide list is kept, not lost.
 * Once a reread succeeds, the retry fills the observable hide-list cache, which wakes every reader that saw the key
 * missing, and republishes the mounted timelines of the recovered conversations. Nothing more is shown when the
 * store never opens again, and the product outcome for that case is still open.
 */
internal fun WhiteNoiseAppState.scheduleHiddenMessageStoreRecovery(key: String) {
    val recovery =
        synchronized(hiddenMessageStoreRecoveries) {
            hiddenMessageStoreRecoveries.getOrPut(this) { HiddenMessageStoreRecovery() }
        }
    synchronized(recovery) {
        recovery.pendingKeys += key
        if (recovery.job?.isActive != true) {
            recovery.job = mutationsScope.launch { rereadHiddenMessageStore(recovery) }
        }
    }
}

/** Rereads the pending keys after each delay until the store opens or the delays run out. */
private suspend fun WhiteNoiseAppState.rereadHiddenMessageStore(recovery: HiddenMessageStoreRecovery) {
    for (delayMillis in HIDDEN_MESSAGE_STORE_RETRY_DELAYS_MILLIS) {
        delay(delayMillis)
        val keys = synchronized(recovery) { recovery.pendingKeys.toSet() }
        if (keys.isEmpty()) return
        if (publishRecoveredHideLists(keys)) {
            val done =
                synchronized(recovery) {
                    recovery.pendingKeys -= keys
                    recovery.pendingKeys.isEmpty()
                }
            republishMountedTimelines(keys)
            if (done) return
        }
    }
}

/**
 * Reads [keys] once more and, when every one opens, stores each list in the observable cache unless a hide made
 * meanwhile already did. Holding the mutation lock keeps a concurrent hide from being overwritten by an older read.
 */
private suspend fun WhiteNoiseAppState.publishRecoveredHideLists(keys: Set<String>): Boolean =
    hiddenMessageMutationMutex.withLock {
        val read = withContext(Dispatchers.IO) { keys.associateWith(hiddenMessagesStore::readHiddenIdsOrNull) }
        val recovered = read.mapNotNull { (key, ids) -> ids?.let { key to it } }
        if (recovered.size == read.size) {
            recovered.forEach { (key, ids) -> hiddenMessageIdsByAccountGroup.getOrPut(key) { mutableStateOf(ids) } }
        }
        recovered.size == read.size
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
