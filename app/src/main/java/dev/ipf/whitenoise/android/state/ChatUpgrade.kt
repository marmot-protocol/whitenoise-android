package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateMapOf
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.notifications.copyUpgradedChannels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

/** A bind or runtime replacement invalidates the entire read, even when switching back to the same account. */
@Suppress("ReturnCount")
internal suspend fun ChatsController.readChatUpgrade(
    requestedId: String,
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
    val record = runCatchingCancellable { read(owner.label, requestedId) }.getOrNull() ?: return null
    if (current() && record.isStitchedSuccessorOf(requestedId)) {
        appState.moveChatPreferences(owner, requestedId, record.groupIdHex)
        if (current()) upgrades.verified[requestedId] = record.groupIdHex
    }
    return record.takeIf { current() }
}

/** The engine carries its own mutes. Only transfer the app's account-scoped presentation choices here. */
internal suspend fun WhiteNoiseAppState.moveChatPreferences(
    owner: ChatUpgradeOwner,
    previousId: String,
    currentId: String,
) {
    withContext(Dispatchers.IO) {
        val account = owner.label
        if (chatUpgradeOwner(account) != owner) return@withContext
        val resources = conversationAlertPreferences.resources
        val platform =
            runCatchingCancellable {
                resources.remember(account, listOf(previousId))
                appContext.copyUpgradedChannels(account, previousId, currentId, conversationNotificationRouting) {
                    chatUpgradeOwner(account) == owner
                }
            }.onFailure { appStateDebug(it) { "chat platform upgrade pending" } }
        if (chatUpgradeOwner(account) != owner) return@withContext
        chatMutePreferences.moveNotifyMode(account, previousId, currentId)
        conversationAlertPreferences.moveAlertChoices(account, previousId, currentId)
        conversationVibrationPreferences.moveVibrationPattern(account, previousId, currentId)
        memberMutePreferences.moveMemberMutes(account, previousId, currentId)
        chatFolderPreferences.moveChatFolders(account, previousId, currentId)
        ttsAutoReadPreferences.moveConversationOverride(account, previousId, currentId)
        val old = VoiceNoteKey(account, previousId)
        val head = VoiceNoteKey(account, currentId)
        val store = voiceDraftEvictions.draftStore
        val hasDirectory = store.directory(old).isDirectory
        if (hasDirectory) {
            withContext(Dispatchers.Main.immediate) {
                if (chatUpgradeOwner(account) == owner) {
                    voiceNotes.moveDraft(old, head) { chatUpgradeOwner(account) == owner }
                }
            }
        }
        val voicePending = hasDirectory && store.chatName(old) in store.draftDirectories()
        if (platform.isSuccess && !voicePending && chatUpgradeOwner(account) == owner) {
            runCatching { resources.record(account, previousId, currentId) }
                .onFailure { appStateDebug(it) { "chat inventory update pending" } }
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
    val verified = mutableStateMapOf<String, String>()
    var read: suspend (String, String) -> AppGroupRecordFfi = { owner, id ->
        chats.appState.marmotIo { groupDetails(owner, id).group }
    }

    /** A new binding must never inherit another owner's routes or suspended reads. */
    fun clear() {
        pending.clear()
        verified.clear()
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
        probe.reading = true
        chats.recomputeScope.launch {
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
            probe.reading = false
        }
    }
}

/** Enumerate only groups with device-specific choices, including pre-index choices where ids are known. */
internal suspend fun WhiteNoiseAppState.chatPreferenceIds(
    owner: String,
    knownIds: Collection<String>,
): Set<String> =
    withContext(Dispatchers.IO) {
        val speech = ttsAutoReadPreferences.state.value.overrides.keys
        val spoken = speech.filter { it.substringBeforeLast('|') == owner }.map { it.substringAfterLast('|') }
        notificationPreferenceIds(owner, knownIds) + chatFolderPreferences.upgradeCandidates(owner) + spoken
    }

/** A headless push needs only preferences that affect notification delivery. */
internal suspend fun WhiteNoiseAppState.notificationPreferenceIds(
    owner: String,
    knownIds: Collection<String>,
): Set<String> =
    withContext(Dispatchers.IO) {
        memberMutePreferences.awaitReady()
        val modes = chatMutePreferences.state.value.notificationModes
        val modeIds = modes.keys.filter { it.substringBeforeLast('|') == owner }.map { it.substringAfterLast('|') }
        memberMutePreferences.groupIdsForAccount(owner) +
            conversationVibrationPreferences.groupIdsForAccount(owner) +
            conversationAlertPreferences.groupIdsForAccount(owner, knownIds) +
            modeIds + pendingResourceIds(owner)
    }

/** Only pending inventory entries need a fresh native read. Completed aliases exist solely for cleanup. */
private fun WhiteNoiseAppState.pendingResourceIds(owner: String): Set<String> =
    runCatching {
        conversationAlertPreferences.resources
            .entries(owner)
            .filter { (id, head) -> id == head }
            .keys
    }.getOrDefault(emptySet())

/** A restart can skip retirement. Only compare ids against complete group snapshots, never a viewport. */
internal suspend fun ChatsController.restoreChatUpgrades(previous: Map<String, AppGroupRecordFfi>) {
    val owner = appState.chatUpgradeOwner(accountRef) ?: return
    if (owner.label != appState.activeAccountRef) return
    val epoch = bindEpoch
    val current = groupRecordsById
    val candidates =
        withContext(Dispatchers.IO) {
            val choices = appState.chatPreferenceIds(owner.label, previous.keys + current.keys)
            (previous.keys + choices) - current.keys
        }
    for (id in candidates) {
        if (!isActiveBindEpoch(epoch) || appState.chatUpgradeOwner(accountRef) != owner) break
        readChatUpgrade(id)
    }
}
