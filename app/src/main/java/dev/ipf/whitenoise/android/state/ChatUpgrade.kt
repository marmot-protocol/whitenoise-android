package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateMapOf
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.notifications.NotificationChannelWriteGuard
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

/**
 * A successor id in a retired record is only a hint. Only a native read of the old id that returns a
 * different record proves MDK joined and authenticated the successor, including multi-hop upgrades.
 */
internal fun AppGroupRecordFfi.isStitchedSuccessorOf(requestedId: String): Boolean =
    requestedId.isNotBlank() && groupIdHex.isNotBlank() && !groupIdHex.equals(requestedId, ignoreCase = true)

/** Capture the account identity too, since a label can be reused without replacing the runtime. */
internal data class ChatUpgradeOwner(
    val label: String,
    val accountId: String,
    val generation: Int,
)

/** Platform channel readiness and any profile write that the full preference move must retry. */
internal data class ChatUpgradeDelivery(
    val platformMoved: Boolean,
    val profileFailure: Throwable?,
)

private data class ChatPreferenceMoveLifetime(
    val current: () -> Boolean,
    val owns: () -> Boolean,
    val cleanupEpoch: Long,
    val pendingDraftPredecessor: String? = null,
)

/** Background notifications may belong to another signed-in account. */
internal fun WhiteNoiseAppState.chatUpgradeOwner(label: String?): ChatUpgradeOwner? =
    if (!accountListLoaded && accounts.isEmpty()) {
        chatMuteOwner.upgrades.startingOwner(label, runtimeGeneration)
    } else {
        accounts
            .singleOrNull { it.label == label && !it.signedOut }
            ?.let { ChatUpgradeOwner(it.label, it.accountIdHex, runtimeGeneration) }
    }

/** A bind or runtime replacement invalidates the entire read, even when switching back to the same account. */
@Suppress("ReturnCount")
internal suspend fun ChatsController.readChatUpgrade(
    requestedId: String,
    readUnavailable: () -> Unit = {},
    read: suspend (String, String) -> AppGroupRecordFfi = upgrades.read,
): AppGroupRecordFfi? {
    val owner = appState.chatUpgradeOwner(accountRef) ?: return null
    val epoch = bindEpoch
    val selection = appState.chatMuteOwner.upgradeSelectionLifetime
    val selectionEpoch = selection.capture()

    /** A result must still belong to the same selection and controller binding. */
    fun current(): Boolean =
        isActiveBindEpoch(epoch) &&
            boundAccountRef == owner.label &&
            accountRef == owner.label &&
            selection.isCurrent(selectionEpoch) &&
            appState.activeAccountRef == owner.label &&
            appState.chatUpgradeOwner(owner.label) == owner

    if (!current()) return null
    val cleanupEpoch = NotificationChannelWriteGuard.captureEpoch()
    return appState.chatMuteOwner.upgrades.withLookup(owner, requestedId) {
        if (!current()) return@withLookup null
        val record =
            runCatchingCancellable { read(owner.label, requestedId) }
                .onFailure { readUnavailable() }
                .getOrNull() ?: return@withLookup null
        if (current() && record.isStitchedSuccessorOf(requestedId)) {
            appState.chatMuteOwner.upgrades.movePreferences(
                appState,
                ChatUpgradeMove(owner, requestedId, record.groupIdHex, selectionEpoch, cleanupEpoch),
            ) { account, previous -> read(account, previous).groupIdHex }
            if (current()) upgrades.confirm(requestedId, record.groupIdHex)
        }
        record.takeIf { current() }
    }
}

/** The engine carries its own mutes. Only transfer the app's account-scoped presentation choices here. */
internal suspend fun WhiteNoiseAppState.moveChatPreferences(
    owner: ChatUpgradeOwner,
    previousId: String,
    currentId: String,
    cleanupEpoch: Long = NotificationChannelWriteGuard.captureEpoch(),
    notificationChoicesReady: (String) -> Unit = {},
    readReplacement: suspend (String, String) -> String? = this::readNotificationUpgradeTarget,
    stillCurrent: () -> Boolean = { true },
): Boolean =
    withContext(Dispatchers.IO) {
        val account = owner.label
        val scope = coroutineContext
        val owns = { stillCurrent() && chatUpgradeOwner(account) == owner }
        val current = { scope.isActive && owns() }
        if (!current()) return@withContext false
        runCatchingCancellable {
            val resources = conversationAlertPreferences.resources
            val pending = resources.pendingEntries(account)
            val intermediates =
                verifiedIntermediateChoices(pending, previousId, currentId) { id ->
                    if (current()) readReplacement(account, id) else null
                }
            val lifetime = ChatPreferenceMoveLifetime(current, owns, cleanupEpoch)
            // A confirmed local deletion retires captures before it deletes the platform inventory.
            localGroupDeleteCleanupMutex.withLock {
                if (!current()) return@withLock false
                val latestPending = resources.pendingEntries(account)
                if ((intermediates + previousId).any { latestPending[it] != pending[it] }) return@withLock false
                // Pending targets may still have newer choices to save. Completed aliases can safely
                // carry a late foreground probe forward through the resource journal.
                val nextDestination = latestPending[currentId]
                if (nextDestination != null && !nextDestination.equals(currentId, ignoreCase = true)) {
                    return@withLock false
                }
                val waitingDrafts =
                    moveIntermediateChatPreferences(owner, currentId, intermediates, pending, lifetime)
                        ?: return@withLock false
                val waiting = pending[previousId]?.takeIf(waitingDrafts::contains)
                val transfer = lifetime.copy(pendingDraftPredecessor = waiting)
                // The existing retry can finish the older draft once its durable predecessor advances.
                val settingsSaved =
                    commitChatPreferenceMove(owner, previousId, currentId, transfer, notificationChoicesReady)
                settingsSaved && waiting == null
            }
        }.onFailure { appStateDebug(it) { "chat preferences upgrade pending" } }.getOrDefault(false)
    }

/** Newer settings must be saved first. A remaining intermediate draft only defers older drafts. */
private suspend fun WhiteNoiseAppState.moveIntermediateChatPreferences(
    owner: ChatUpgradeOwner,
    target: String,
    intermediates: List<String>,
    pending: Map<String, String>,
    lifetime: ChatPreferenceMoveLifetime,
): Set<String>? {
    val resources = conversationAlertPreferences.resources
    val waitingDrafts = hashSetOf<String>()
    for (intermediate in intermediates) {
        if (!upgradeStillAllowed(lifetime.cleanupEpoch, owner.label, intermediate, target)) continue
        val waiting = pending[intermediate]?.takeIf(waitingDrafts::contains)
        val transfer = lifetime.copy(pendingDraftPredecessor = waiting)
        if (!commitChatPreferenceMove(owner, intermediate, target, transfer) {}) return null
        if (intermediate in resources.pendingEntries(owner.label)) waitingDrafts += intermediate
    }
    return waitingDrafts
}

/** Only owner-keyed native confirmation lets an intermediate chat supply choices to the latest chat. */
private suspend fun verifiedIntermediateChoices(
    pending: Map<String, String>,
    previousId: String,
    currentId: String,
    readReplacement: suspend (String) -> String?,
): List<String> {
    val visited = hashSetOf(previousId.lowercase(), currentId.lowercase())
    val verified = mutableListOf<String>()
    var intermediate = pending[previousId]
    while (intermediate != null && visited.add(intermediate.lowercase())) {
        if (!currentId.equals(readReplacement(intermediate), ignoreCase = true)) break
        verified += intermediate
        intermediate = pending[intermediate]
    }
    return verified.asReversed()
}

/** Leave other pending predecessors linked until this chat's newer choices are durable. */
@Suppress("ReturnCount") // A retired owner or deleted source cannot write into its successor.
private suspend fun WhiteNoiseAppState.commitChatPreferenceMove(
    owner: ChatUpgradeOwner,
    previousId: String,
    currentId: String,
    lifetime: ChatPreferenceMoveLifetime,
    notificationChoicesReady: (String) -> Unit,
): Boolean {
    val account = owner.label
    val current = lifetime.current
    if (!current() || !upgradeStillAllowed(lifetime.cleanupEpoch, account, previousId, currentId)) return false
    val resources = conversationAlertPreferences.resources
    val target =
        resources.begin(
            account,
            previousId,
            currentId,
            keepPendingPredecessors = true,
            pendingDraftPredecessor = lifetime.pendingDraftPredecessor,
            stillCurrent = current,
        ) ?: return false
    if (!upgradeStillAllowed(lifetime.cleanupEpoch, account, previousId, target)) return false
    val delivery = moveChatDeliveryChoices(account, previousId, target, current, notificationChoicesReady)
    if (!current()) return false
    return finishChatPreferencesMove(owner, previousId, target, delivery, lifetime)
}

/** Finish the other local stores before retiring the persisted predecessor record. */
private suspend fun WhiteNoiseAppState.finishChatPreferencesMove(
    owner: ChatUpgradeOwner,
    previousId: String,
    target: String,
    delivery: ChatUpgradeDelivery,
    lifetime: ChatPreferenceMoveLifetime,
): Boolean {
    val account = owner.label
    val current = lifetime.current
    chatFolderPreferences.moveChatFolders(account, previousId, target, current)
    if (!current()) return false
    ttsAutoReadPreferences.moveConversationOverride(account, previousId, target, current)
    val remainingFailure =
        listOf(
            delivery.profileFailure,
            runCatchingCancellable { moveRemainingChatPreferences(account, previousId, target, current) }
                .exceptionOrNull(),
            runCatchingCancellable { moveChatSettings(owner, previousId, target, current).getOrThrow() }
                .exceptionOrNull(),
        ).firstOrNull { it != null }
    return if (!current()) {
        false
    } else {
        if (lifetime.pendingDraftPredecessor == null) {
            val oldTake = VoiceNoteKey(account, previousId)
            val newTake = VoiceNoteKey(account, target)
            moveVoiceTake(oldTake, newTake, lifetime) { movedTo, ownsAttempt ->
                if (delivery.platformMoved && remainingFailure == null) {
                    conversationAlertPreferences.resources.complete(
                        account,
                        previousId,
                        movedTo.groupIdHex,
                        ownsAttempt,
                    )
                }
            }
        }
        remainingFailure?.let { throw it }
        delivery.platformMoved && current()
    }
}

/** A removal committed while a native read was suspended invalidates both sides of that read. */
internal fun upgradeStillAllowed(
    epoch: Long,
    account: String,
    old: String,
    head: String,
): Boolean =
    synchronized(UserEventNotificationGroup.mutationLock) {
        listOf(old, head).all { id ->
            NotificationChannelWriteGuard.isCurrent(epoch, account, conversationShortcutId(account, id))
        }
    }

/** A failed transfer can resume within this process, or from the encrypted inventory at next launch. */
private suspend fun WhiteNoiseAppState.moveVoiceTake(
    old: VoiceNoteKey,
    head: VoiceNoteKey,
    lifetime: ChatPreferenceMoveLifetime,
    complete: (VoiceNoteKey, () -> Boolean) -> Unit,
) {
    val current = lifetime.current
    if (voiceNotesLazy.isInitialized()) {
        withContext(Dispatchers.Main.immediate) { if (current()) voiceNotes.upgrades.retarget(old, head) }
    }
    if (!voiceDraftEvictions.draftStore.directory(old).isDirectory) {
        complete(head, current)
        return
    }
    withContext(Dispatchers.Main.immediate) {
        if (!current()) return@withContext
        val recorder = voiceNotes

        /** Completes the journal only after the current attempt moves the voice draft. */
        suspend fun attempt(
            destination: VoiceNoteKey,
            ownsAttempt: () -> Boolean,
        ): Boolean =
            runCatchingCancellable {
                val moved = recorder.moveDraft(old, destination, ownsAttempt)
                if (moved) withContext(Dispatchers.IO) { complete(destination, ownsAttempt) }
                moved
            }.onFailure { appStateDebug(it) { "voice draft upgrade pending" } }.getOrDefault(false)

        if (!attempt(head, current) && current()) {
            val resources = conversationAlertPreferences.resources
            recorder.upgrades.defer(old, head, { recorder.upgradeBusy(old, it) }, lifetime.owns) {
                val retryContext = currentCoroutineContext()
                val ownsRetry = { retryContext.isActive && lifetime.owns() }
                localGroupDeleteCleanupMutex.withLock {
                    if (!ownsRetry()) return@withLock true
                    // A later verified replacement may have superseded the original destination.
                    val target =
                        withContext(Dispatchers.IO) {
                            runCatching {
                                val destinations = resources.entries(old.accountRef, followPendingAliases = false)
                                destinations[old.groupIdHex]?.takeIf { latest ->
                                    upgradeStillAllowed(lifetime.cleanupEpoch, old.accountRef, old.groupIdHex, latest)
                                }
                            }
                        }
                    if (target.isFailure) return@withLock false
                    val latest = target.getOrNull() ?: return@withLock true
                    if (!ownsRetry()) return@withLock true
                    val next = head.copy(groupIdHex = latest)
                    recorder.upgrades.retarget(old, next)
                    attempt(next, ownsRetry)
                }
            }
        }
    }
}

/**
 * MDK can emit a cached retirement without a hint immediately before the successor arrives.
 * Coalesce arrivals during the first lookup and retry on a newly seen or newly joined group.
 * Mutation and publication run on the controller's main scope, under the current bind epoch.
 */
internal class ChatUpgradeProbes(
    private val chats: ChatsController,
) {
    private class Pending(
        var hint: String?,
        var reading: Boolean = false,
        var retry: Boolean = false,
    )

    private val pending = mutableMapOf<String, Pending>()
    private val retryingDiscovery = AtomicBoolean(false)
    private val discoveryRetryLock = Any()
    private var discoveryRetryJob: Job? = null
    private var discoveryRetryAttempt = 0
    internal var discoveryRetryDelayMillis: (Int) -> Long = ::chatUpgradeRetryDelayMillis
    val verified = mutableStateMapOf<String, String>()
    var read: suspend (String, String) -> AppGroupRecordFfi = { owner, id ->
        chats.appState.marmotIo { groupDetails(owner, id).group }
    }

    /** Resolve both sides of a late confirmation so foreground comparisons use one current id. */
    fun confirm(
        previous: String,
        next: String,
    ) {
        val target = verified[next] ?: next
        if (target == previous) return
        verified.filterValues { it == previous }.keys.forEach { verified[it] = target }
        verified[previous] = target
    }

    /** A new binding must never inherit another owner's routes or suspended reads. */
    fun clear() {
        pending.clear()
        verified.clear()
        cancelDiscoveryRetry()
        retryingDiscovery.set(false)
    }

    /** Cancels any scheduled cold-start discovery backoff retry for the bound chat list. */
    fun cancelDiscoveryRetry() {
        val job =
            synchronized(discoveryRetryLock) {
                discoveryRetryAttempt = 0
                discoveryRetryJob.also { discoveryRetryJob = null }
            }
        job?.cancel()
    }

    /** Whether a scheduled cold-start discovery retry is currently pending for the bound chat list. */
    internal fun hasScheduledDiscoveryRetry(): Boolean =
        synchronized(discoveryRetryLock) {
            discoveryRetryJob?.isActive == true
        }

    /** Schedules an account-scoped cold-start discovery retry with backoff for the active chat-list binding. */
    fun scheduleDiscoveryRetry(
        owner: ChatUpgradeOwner,
        epoch: Long,
    ) {
        if (!chats.isActiveBindEpoch(epoch) || chats.appState.chatUpgradeOwner(chats.accountRef) != owner) return
        synchronized(discoveryRetryLock) {
            if (discoveryRetryJob?.isActive == true) return
            val delayMs = discoveryRetryDelayMillis(discoveryRetryAttempt)
            discoveryRetryAttempt += 1
            discoveryRetryJob =
                chats.recomputeScope.launch {
                    delay(delayMs)
                    synchronized(discoveryRetryLock) {
                        if (discoveryRetryJob === coroutineContext[Job]) discoveryRetryJob = null
                    }
                    val active =
                        chats.isActiveBindEpoch(epoch) && chats.appState.chatUpgradeOwner(chats.accountRef) == owner
                    if (active) retryDiscoveryIfNeeded()
                }
        }
    }

    /** Re-runs cold-start preference discovery for the bound account once an unavailable store recovers. */
    fun retryDiscoveryIfNeeded() {
        val owner = chats.appState.chatUpgradeOwner(chats.accountRef) ?: return
        val upgrades = chats.appState.chatMuteOwner.upgrades
        val shouldRetry =
            upgrades.needsDiscoveryRetry(owner.label, owner) &&
                retryingDiscovery.compareAndSet(false, true)
        if (!shouldRetry) return
        val epoch = chats.bindEpoch
        chats.recomputeScope.launch {
            try {
                chats.restoreChatUpgrades(emptyMap())
            } finally {
                retryingDiscovery.set(false)
                val active =
                    chats.isActiveBindEpoch(epoch) &&
                        chats.appState.chatUpgradeOwner(chats.accountRef) == owner &&
                        upgrades.needsDiscoveryRetry(owner.label, owner)
                if (active) scheduleDiscoveryRetry(owner, epoch)
            }
        }
    }

    /** A partial invitation can be projected before the replacement is joined locally. */
    private fun AppGroupRecordFfi.joined(): Boolean {
        val activeMember = selfMembership == SelfMembershipFfi.MEMBER && !leaveRequestPending
        return activeMember && !pendingConfirmation
    }

    /** Re-read a newly retired id even if the cached record has no successor metadata yet. */
    fun changed(
        record: AppGroupRecordFfi,
        previous: AppGroupRecordFfi?,
    ) {
        val id = record.groupIdHex
        if (!record.isRetired && pending.isNotEmpty()) retryOnArrival(record, previous)
        if (record.reinitialized && id !in verified) {
            val hint = record.successorGroupIdHex
            val probe = pending[id] ?: Pending(hint)
            if (id !in pending || (hint != null && !hint.equals(probe.hint, ignoreCase = true))) {
                pending[id] = probe
                probe.hint = hint
                request(id, probe)
            }
        }
    }

    /** An unrelated edit to an existing group must not probe every suspended predecessor. */
    private fun retryOnArrival(
        record: AppGroupRecordFfi,
        previous: AppGroupRecordFfi?,
    ) {
        if (previous != null && (!record.joined() || previous.joined())) return
        val id = record.groupIdHex
        val waiting = pending.filterValues { it.hint == null || id.equals(it.hint, ignoreCase = true) }
        waiting.forEach { (old, probe) -> request(old, probe) }
    }

    /** Finish the in-flight read first. A verified redirect also wakes an open predecessor route. */
    private fun request(
        id: String,
        probe: Pending,
    ) {
        if (probe.reading) {
            probe.retry = true
            return
        }
        if (!chats.recomputeScope.isActive) return
        probe.reading = true
        var entered = false
        val job =
            chats.recomputeScope.launch {
                entered = true
                try {
                    do {
                        probe.retry = false
                        val result = chats.readChatUpgrade(id)
                        if (pending[id] !== probe) break
                        if (result != null && result.isStitchedSuccessorOf(id)) {
                            pending.remove(id)
                            probe.retry = false
                        } else {
                            probe.hint = result?.successorGroupIdHex ?: probe.hint
                        }
                    } while (probe.retry)
                } finally {
                    probe.reading = false
                    val shouldRetry = probe.retry && pending[id] === probe && chats.recomputeScope.isActive
                    if (!shouldRetry) {
                        probe.retry = false
                    } else {
                        request(id, probe)
                    }
                }
            }
        job.invokeOnCompletion {
            if (!entered) {
                probe.reading = false
                probe.retry = false
            }
        }
    }
}
