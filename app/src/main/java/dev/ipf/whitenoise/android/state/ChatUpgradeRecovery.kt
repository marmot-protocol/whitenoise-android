package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.whitenoise.android.notifications.NotificationChannelWriteGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Enumerate only groups with device-specific choices, including pre-index choices where ids are known. */
internal suspend fun WhiteNoiseAppState.chatPreferenceIds(
    owner: String,
    knownIds: Collection<String>,
    listedIds: Set<String> = emptySet(),
    inventoryUnavailable: () -> Unit = {},
): Set<String> = chatPreferenceRecovery(owner, knownIds, listedIds, inventoryUnavailable).candidates

private data class ChatPreferenceRecovery(
    val candidates: Set<String>,
    val pendingMoves: Set<String>,
)

/** Distinguishes previously verified pending predecessors from unconfirmed discovery candidates. */
private suspend fun WhiteNoiseAppState.chatPreferenceRecovery(
    owner: String,
    knownIds: Collection<String>,
    listedIds: Set<String>,
    inventoryUnavailable: () -> Unit,
): ChatPreferenceRecovery =
    withContext(Dispatchers.IO) {
        val speech = ttsAutoReadPreferences.state.value.overrides.keys
        val spoken = speech.filter { it.substringBeforeLast('|') == owner }.map { it.substringAfterLast('|') }
        val discovery = discoverNotificationPreferences(owner, knownIds, inventoryUnavailable)
        val choices =
            discovery.preferenceIds + chatFolderPreferences.upgradeCandidates(owner) +
                spoken + remainingChatPreferenceIds(owner, inventoryUnavailable)
        ChatPreferenceRecovery((choices - listedIds) + discovery.pendingMoves.keys, discovery.pendingMoves.keys)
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
        val unmutedMembers = memberMutePreferences.explicitUnmutes()
        val modes = chatMutePreferences.state.value
        val alerts = conversationAlertPreferences.state.value
        val vibration = conversationVibrationPreferences.revision()
        val modeIds =
            modes.notificationModes.keys
                .filter { it.substringBeforeLast('|') == owner }
                .map { it.substringAfterLast('|') }
        var profiles = notificationProfiles.state.value
        val profileChats =
            runCatching {
                notificationProfiles.allowedChatGroupIdsForAccount(owner) { profiles = it }
            }.onFailure { inventoryUnavailable() }.getOrDefault(emptySet())
        val pending =
            runCatching {
                conversationAlertPreferences.resources.pendingEntries(owner)
            }.onFailure { inventoryUnavailable() }.getOrDefault(emptyMap())
        val preferenceIds =
            memberMutePreferences.groupIdsForAccount(owner) +
                conversationVibrationPreferences.groupIdsForAccount(owner) +
                conversationAlertPreferences.groupIdsForAccount(owner, knownIds) +
                modeIds + profileChats + pending.keys
        NotificationPreferenceDiscovery(
            preferenceIds = preferenceIds,
            pendingMoves = pending.filter { (id, target) -> id != target },
            inventory = inventory,
            members = members,
            unmutedMembers = unmutedMembers,
            modes = modes,
            alerts = alerts,
            vibration = vibration,
            profiles = profiles,
        )
    }

/** Resume recorded chat moves and attachment cleanup after account activation. */
internal fun WhiteNoiseAppState.schedulePostBootstrapRecovery() {
    resumeBackgroundChatUpgrades()
    scheduleAttachmentRemovalDrain()
}

/** Restore recorded moves even for signed-in accounts without a foreground chat controller. */
private fun WhiteNoiseAppState.resumeBackgroundChatUpgrades() {
    val foreground = activeAccountRef
    val cleanupEpoch = NotificationChannelWriteGuard.captureEpoch()
    accounts
        .mapNotNull { account -> chatUpgradeOwner(account.label)?.takeUnless { it.label == foreground } }
        .forEach { owner ->
            mutationsScope.launch(Dispatchers.IO) { recoverRecordedChatUpgrades(owner, cleanupEpoch) }
        }
}

/** Recheck the recorded relationship in MDK before handing its writes to the existing keyed retry lane. */
private suspend fun WhiteNoiseAppState.recoverRecordedChatUpgrades(
    owner: ChatUpgradeOwner,
    cleanupEpoch: Long,
) {
    val checked = mutableMapOf<String, String>()
    var attempt = 0
    while (chatUpgradeOwner(owner.label) == owner) {
        val pending =
            runCatchingCancellable { conversationAlertPreferences.resources.pendingEntries(owner.label) }
                .onFailure { appStateDebug(it) { "chat upgrade startup inventory unavailable" } }
                .getOrNull()
        var tryAgain = pending == null
        for ((previous, target) in pending.orEmpty()) {
            if (previous == target || checked[previous] == target) continue
            val move = ChatUpgradeMove(owner, previous, target, selectionEpoch = null, cleanupEpoch = cleanupEpoch)
            if (move.current(this)) {
                val result = move.reconcileNotification(this, ::readNotificationUpgradeTarget, recorded = true)
                if (result.postGate is NotificationUpgradePostGate.Verification) {
                    tryAgain = true
                } else {
                    checked[previous] = target
                }
            }
        }
        if (!tryAgain) return
        delay(chatUpgradeRetryDelayMillis(attempt++))
    }
}

/** A restart can skip retirement. Only compare ids against complete group snapshots, never a viewport. */
internal suspend fun ChatsController.restoreChatUpgrades(previous: Map<String, AppGroupRecordFfi>) {
    val owner = appState.chatUpgradeOwner(accountRef)?.takeIf { it.label == appState.activeAccountRef } ?: return
    val epoch = bindEpoch
    val current = groupRecordsById
    val selection = appState.chatMuteOwner.upgradeSelectionLifetime.capture()

    var recoveryUnavailable = false
    val recovery =
        withContext(Dispatchers.IO) {
            val choices =
                appState.chatPreferenceRecovery(owner.label, previous.keys + current.keys, current.keys) {
                    recoveryUnavailable = true
                }
            val scoped = appState.scopedSettings.chatIds(SettingOwner(owner.label, owner.accountId))
            val candidates = ((previous.keys + scoped) - current.keys) + choices.candidates
            choices.copy(candidates = candidates)
        }
    if (!ownsChatPreferenceRecovery(owner, epoch, selection)) return
    val needsReadResults = !recoveryUnavailable && recovery.pendingMoves.isNotEmpty()
    if (!needsReadResults) updateChatPreferenceRecoveryRetry(owner, epoch, recoveryUnavailable)
    for (id in recovery.candidates) {
        if (!ownsChatPreferenceRecovery(owner, epoch, selection)) return
        readChatUpgrade(id, readUnavailable = { if (id in recovery.pendingMoves) recoveryUnavailable = true })
    }
    if (needsReadResults && ownsChatPreferenceRecovery(owner, epoch, selection)) {
        updateChatPreferenceRecoveryRetry(owner, epoch, recoveryUnavailable)
    }
}

/** A delayed discovery result must still belong to the same foreground controller and selection. */
private fun ChatsController.ownsChatPreferenceRecovery(
    owner: ChatUpgradeOwner,
    epoch: Long,
    selection: Long,
): Boolean =
    isActiveBindEpoch(epoch) &&
        appState.activeAccountRef == owner.label &&
        appState.chatMuteOwner.upgradeSelectionLifetime.isCurrent(selection) &&
        appState.chatUpgradeOwner(accountRef) == owner

/** An unavailable store or pending lookup keeps the existing discovery backoff armed. */
private fun ChatsController.updateChatPreferenceRecoveryRetry(
    owner: ChatUpgradeOwner,
    epoch: Long,
    unavailable: Boolean,
) {
    if (unavailable) {
        appState.chatMuteOwner.upgrades.noteDiscoveryUnavailable(owner)
        upgrades.scheduleDiscoveryRetry(owner, epoch)
    } else {
        appState.chatMuteOwner.upgrades.clearDiscoveryRetry(owner)
        upgrades.cancelDiscoveryRetry()
    }
}

/** Use the same capped backoff for inventory failures and already verified preference moves. */
internal fun chatUpgradeRetryDelayMillis(attempt: Int): Long =
    (INITIAL_DISCOVERY_RETRY_MS shl attempt.coerceIn(0, MAX_DISCOVERY_RETRY_SHIFT))
        .coerceAtMost(MAX_DISCOVERY_RETRY_MS)

private const val INITIAL_DISCOVERY_RETRY_MS = 500L
private const val MAX_DISCOVERY_RETRY_MS = 30_000L
private const val MAX_DISCOVERY_RETRY_SHIFT = 6
