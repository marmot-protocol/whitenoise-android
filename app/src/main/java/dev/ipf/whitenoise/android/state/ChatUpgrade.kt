package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateMapOf
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.notifications.NotificationChannelWriteGuard
import dev.ipf.whitenoise.android.notifications.NotificationProfilesState
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.notifications.copyUpgradedChannels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

/** Background notifications may belong to another signed-in account. */
internal fun WhiteNoiseAppState.chatUpgradeOwner(label: String?): ChatUpgradeOwner? =
    if (!accountListLoaded && accounts.isEmpty()) {
        chatMuteOwner.upgrades.startingOwner(label, runtimeGeneration)
    } else {
        accounts
            .singleOrNull { it.label == label && !it.signedOut }
            ?.let { ChatUpgradeOwner(it.label, it.accountIdHex, runtimeGeneration) }
    }

/**
 * A bind or runtime replacement invalidates the entire read, even when switching back to the same account.
 * [moveUnsaved] runs when the chat has a successor but the move could not be recorded.
 */
@Suppress("ReturnCount")
internal suspend fun ChatsController.readChatUpgrade(
    requestedId: String,
    moveUnsaved: () -> Unit = {},
    read: suspend (String, String) -> AppGroupRecordFfi = upgrades.read,
): AppGroupRecordFfi? {
    val owner = appState.chatUpgradeOwner(accountRef) ?: return null
    val epoch = bindEpoch

    fun current(): Boolean =
        isActiveBindEpoch(epoch) &&
            boundAccountRef == owner.label &&
            accountRef == owner.label &&
            appState.activeAccountRef == owner.label &&
            appState.chatUpgradeOwner(owner.label) == owner

    if (!current()) return null
    val cleanupEpoch = NotificationChannelWriteGuard.captureEpoch()
    return appState.chatMuteOwner.upgrades.withLookup(owner, requestedId) {
        if (!current()) return@withLookup null
        val record = runCatchingCancellable { read(owner.label, requestedId) }.getOrNull() ?: return@withLookup null
        if (current() && record.isStitchedSuccessorOf(requestedId)) {
            appState.moveChatPreferences(owner, requestedId, record.groupIdHex, cleanupEpoch, moveUnsaved)
            if (current()) upgrades.confirm(requestedId, record.groupIdHex)
        }
        record.takeIf { current() }
    }
}

/**
 * The engine carries its own mutes. Only transfer the app's account-scoped presentation choices here.
 * [unsaved] runs when the inventory could not record a step of the move, which leaves it for a later attempt.
 */
internal suspend fun WhiteNoiseAppState.moveChatPreferences(
    owner: ChatUpgradeOwner,
    previousId: String,
    currentId: String,
    cleanupEpoch: Long = NotificationChannelWriteGuard.captureEpoch(),
    unsaved: () -> Unit = {},
): Boolean =
    withContext(Dispatchers.IO) {
        val account = owner.label
        val current = { chatUpgradeOwner(account) == owner }
        if (!current()) return@withContext false
        val reportUnsaved = { failure: Throwable -> if (failure is ChatUpgradeUnsavedException) unsaved() }
        runCatchingCancellable {
            val resources = conversationAlertPreferences.resources
            // A confirmed local deletion retires captures before it deletes the platform inventory.
            localGroupDeleteCleanupMutex.withLock {
                if (!upgradeStillAllowed(cleanupEpoch, account, previousId, currentId)) return@withLock false
                val target = resources.begin(account, previousId, currentId, current) ?: return@withLock false
                val platform =
                    runCatchingCancellable {
                        appContext.copyUpgradedChannels(
                            account,
                            previousId,
                            target,
                            conversationNotificationRouting,
                            current,
                        )
                    }.onFailure {
                        appStateDebug(it) { "chat platform upgrade pending" }
                        reportUnsaved(it)
                    }
                if (!current()) return@withLock false
                chatMutePreferences.moveNotifyMode(account, previousId, target)
                conversationAlertPreferences.moveAlertChoices(account, previousId, target)
                conversationVibrationPreferences.moveVibrationPattern(account, previousId, target)
                memberMutePreferences.moveMemberMutes(account, previousId, target)
                chatFolderPreferences.moveChatFolders(account, previousId, target)
                ttsAutoReadPreferences.moveConversationOverride(account, previousId, target)
                val remainingFailure =
                    listOf(
                        runCatchingCancellable { moveRemainingChatPreferences(account, previousId, target) },
                        runCatchingCancellable { moveChatSettings(owner, previousId, target, current).getOrThrow() },
                    ).firstNotNullOfOrNull { it.exceptionOrNull() }
                moveVoiceTake(VoiceNoteKey(account, previousId), VoiceNoteKey(account, target), current) { movedTo ->
                    if (platform.isSuccess && remainingFailure == null) {
                        runCatching { resources.complete(account, previousId, movedTo.groupIdHex, current) }
                            .onFailure(reportUnsaved)
                            .getOrThrow()
                    }
                }
                remainingFailure?.let { throw it }
                platform.isSuccess && current()
            }
        }.onFailure {
            appStateDebug(it) { "chat preferences upgrade pending" }
            reportUnsaved(it)
        }.getOrDefault(false)
    }

/** A removal committed while a native read was suspended invalidates both sides of that read. */
private fun upgradeStillAllowed(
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
    current: () -> Boolean,
    complete: (VoiceNoteKey) -> Unit,
) {
    if (voiceNotesLazy.isInitialized()) {
        withContext(Dispatchers.Main.immediate) { voiceNotes.upgrades.retarget(old, head) }
    }
    if (!voiceDraftEvictions.draftStore.directory(old).isDirectory) {
        complete(head)
        return
    }
    withContext(Dispatchers.Main.immediate) {
        if (!current()) return@withContext
        val recorder = voiceNotes

        suspend fun attempt(destination: VoiceNoteKey): Boolean =
            runCatchingCancellable {
                val moved = recorder.moveDraft(old, destination, current)
                if (moved) withContext(Dispatchers.IO) { complete(destination) }
                moved
            }.onFailure { appStateDebug(it) { "voice draft upgrade pending" } }.getOrDefault(false)

        if (!attempt(head) && current()) {
            val resources = conversationAlertPreferences.resources
            recorder.upgrades.defer(old, head, { recorder.upgradeBusy(old, it) }, current) {
                localGroupDeleteCleanupMutex.withLock {
                    // A later verified replacement may have superseded the original destination.
                    val target =
                        withContext(Dispatchers.IO) {
                            runCatching { resources.entries(old.accountRef)[old.groupIdHex] }
                        }
                    if (target.isFailure) return@withLock false
                    val latest = target.getOrNull() ?: return@withLock true
                    val next = head.copy(groupIdHex = latest)
                    recorder.upgrades.retarget(old, next)
                    attempt(next)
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
    private var unreadPasses = 0
    internal var discoveryRetryDelayMillis: (Int) -> Long = { attempt ->
        (INITIAL_DISCOVERY_RETRY_MS shl attempt.coerceIn(0, MAX_DISCOVERY_RETRY_SHIFT))
            .coerceAtMost(MAX_DISCOVERY_RETRY_MS)
    }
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
        unreadPasses = 0
        cancelDiscoveryRetry()
        retryingDiscovery.set(false)
    }

    /**
     * Whether a discovery pass that ended with [unread] chats should run again. Such a chat may never become readable,
     * so this gives up after [MAX_UNREAD_RETRIES] passes in a row.
     */
    fun shouldRetryReads(unread: Boolean): Boolean {
        unreadPasses = if (unread) unreadPasses + 1 else 0
        return unreadPasses in 1..MAX_UNREAD_RETRIES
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

/** Discovery output plus the exact immutable store snapshots inspected, so Session stays current after reloads. */
internal data class NotificationPreferenceDiscovery(
    val preferenceIds: Set<String>,
    val inventory: Long,
    val members: Set<String>,
    val modes: ChatNotificationState,
    val alerts: Map<String, Boolean>,
    val vibration: Map<String, ConversationVibrationPattern>,
    val profiles: NotificationProfilesState,
)

/** Enumerate only groups with device-specific choices, including pre-index choices where ids are known. */
internal suspend fun WhiteNoiseAppState.chatPreferenceIds(
    owner: String,
    knownIds: Collection<String>,
    inventoryUnavailable: () -> Unit = {},
): Set<String> =
    withContext(Dispatchers.IO) {
        val speech = ttsAutoReadPreferences.state.value.overrides.keys
        val spoken = speech.filter { it.substringBeforeLast('|') == owner }.map { it.substringAfterLast('|') }
        notificationPreferenceIds(owner, knownIds, inventoryUnavailable) +
            chatFolderPreferences.upgradeCandidates(owner) +
            spoken +
            remainingChatPreferenceIds(owner, inventoryUnavailable)
    }

/** A headless push needs only preferences that affect notification delivery. */
internal suspend fun WhiteNoiseAppState.notificationPreferenceIds(
    owner: String,
    knownIds: Collection<String>,
    inventoryUnavailable: () -> Unit = {},
): Set<String> = discoverNotificationPreferences(owner, knownIds, inventoryUnavailable).preferenceIds

/** Discovers notification preference ids together with the exact store snapshots used for that discovery. */
internal suspend fun WhiteNoiseAppState.discoverNotificationPreferences(
    owner: String,
    knownIds: Collection<String>,
    inventoryUnavailable: () -> Unit = {},
): NotificationPreferenceDiscovery =
    withContext(Dispatchers.IO) {
        val inventory = ChatUpgradeResources.revision
        memberMutePreferences.awaitReady()
        val members = memberMutePreferences.state.value
        val modes = chatMutePreferences.state.value
        val alerts = conversationAlertPreferences.state.value
        val vibration = conversationVibrationPreferences.state.value
        val modeIds =
            modes.notificationModes.keys
                .filter { it.substringBeforeLast('|') == owner }
                .map { it.substringAfterLast('|') }
        var profiles = notificationProfiles.state.value
        val profileChats =
            runCatching {
                notificationProfiles.allowedChatGroupIdsForAccount(owner) { profiles = it }
            }.onFailure { inventoryUnavailable() }.getOrDefault(emptySet())
        val preferenceIds =
            memberMutePreferences.groupIdsForAccount(owner) +
                conversationVibrationPreferences.groupIdsForAccount(owner) +
                conversationAlertPreferences.groupIdsForAccount(owner, knownIds) +
                modeIds + profileChats + pendingResourceIds(owner, inventoryUnavailable)
        NotificationPreferenceDiscovery(
            preferenceIds = preferenceIds,
            inventory = inventory,
            members = members,
            modes = modes,
            alerts = alerts,
            vibration = vibration,
            profiles = profiles,
        )
    }

/** Only pending inventory entries need a fresh native read. Completed aliases exist solely for cleanup. */
private fun WhiteNoiseAppState.pendingResourceIds(
    owner: String,
    unavailable: () -> Unit,
): Set<String> =
    runCatching {
        conversationAlertPreferences.resources.pending(owner)
    }.onFailure { unavailable() }.getOrDefault(emptySet())

/** A restart can skip retirement. Only compare ids against complete group snapshots, never a viewport. */
internal suspend fun ChatsController.restoreChatUpgrades(previous: Map<String, AppGroupRecordFfi>) {
    val owner = appState.chatUpgradeOwner(accountRef)?.takeIf { it.label == appState.activeAccountRef } ?: return
    val epoch = bindEpoch
    val current = groupRecordsById
    val failuresBefore = appState.chatMuteOwner.upgrades.discoveryFailures
    var inventoryUnavailable = false
    val candidates =
        withContext(Dispatchers.IO) {
            val choices =
                appState.chatPreferenceIds(owner.label, previous.keys + current.keys) {
                    inventoryUnavailable = true
                }
            val scoped = appState.scopedSettings.chatIds(SettingOwner(owner.label, owner.accountId))
            (previous.keys + choices + scoped) - current.keys
        }
    if (!isActiveBindEpoch(epoch) || appState.chatUpgradeOwner(accountRef) != owner) return

    /** Runs this again after a backoff, until a pass can read every chat and save the inventory. */
    fun retryLater() {
        appState.chatMuteOwner.upgrades.noteDiscoveryUnavailable(owner)
        upgrades.scheduleDiscoveryRetry(owner, epoch)
    }
    if (inventoryUnavailable) retryLater()
    var moveUnsaved = false
    var unread = false
    for (id in candidates) {
        readChatUpgrade(id, { moveUnsaved = true }) { label, requestedId ->
            runCatchingCancellable { upgrades.read(label, requestedId) }
                // A chat that no longer exists has nothing left to move.
                .onFailure { if (it !is MarmotKitException.UnknownGroup) unread = true }
                .getOrThrow()
        }
        if (!isActiveBindEpoch(epoch) || appState.chatUpgradeOwner(accountRef) != owner) return
    }
    // The inventory can be read from memory while its key is unavailable, so a failed move needs the retry as well.
    // So does a chat that could not be read, because its move may be the one that failed before.
    // Only a pass that saved everything ends it; ending it earlier would restart the backoff on every attempt.
    // A failure noted since this pass began, by itself or by a pass for a newer snapshot, keeps its retry.
    val retryReads = upgrades.shouldRetryReads(unread)
    if (moveUnsaved || retryReads) {
        retryLater()
    } else if (appState.chatMuteOwner.upgrades.clearDiscoveryRetry(owner, failuresBefore)) {
        upgrades.cancelDiscoveryRetry()
    }
}

private const val INITIAL_DISCOVERY_RETRY_MS = 500L
private const val MAX_DISCOVERY_RETRY_MS = 30_000L
private const val MAX_DISCOVERY_RETRY_SHIFT = 6
private const val MAX_UNREAD_RETRIES = 7
