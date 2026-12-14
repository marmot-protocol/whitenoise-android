package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateMapOf
import dev.ipf.marmotkit.AppGroupRecordFfi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A successor id in a retired record is only a hint. Only a native read of the old id that returns a
 * different record proves MDK joined and authenticated the successor, including multi-hop upgrades.
 */
internal fun AppGroupRecordFfi.isStitchedSuccessorOf(requestedId: String): Boolean =
    requestedId.isNotBlank() && groupIdHex.isNotBlank() && !groupIdHex.equals(requestedId, ignoreCase = true)

/** A bind or runtime replacement invalidates the entire read, even when switching back to the same account. */
@Suppress("ReturnCount")
internal suspend fun ChatsController.readChatUpgrade(
    requestedId: String,
    read: suspend (String, String) -> AppGroupRecordFfi = upgrades.read,
): AppGroupRecordFfi? {
    val owner = accountRef ?: return null
    val epoch = bindEpoch
    val runtime = appState.runtimeGeneration

    fun current(): Boolean =
        isActiveBindEpoch(epoch) &&
            boundAccountRef == owner &&
            accountRef == owner &&
            appState.activeAccountRef == owner &&
            appState.runtimeGeneration == runtime

    if (!current()) return null
    val record = runCatchingCancellable { read(owner, requestedId) }.getOrNull() ?: return null
    if (current() && record.isStitchedSuccessorOf(requestedId)) {
        appState.moveChatPreferences(owner, requestedId, record.groupIdHex)
        if (current()) upgrades.verified[requestedId] = record.groupIdHex
    }
    return record.takeIf { current() }
}

/** The engine carries its own mutes. Only transfer the app's account-scoped presentation choices here. */
internal suspend fun WhiteNoiseAppState.moveChatPreferences(
    account: String,
    previousId: String,
    currentId: String,
) {
    withContext(Dispatchers.IO) {
        chatMutePreferences.moveNotifyMode(account, previousId, currentId)
        conversationAlertPreferences.moveAlertChoices(account, previousId, currentId)
        conversationVibrationPreferences.moveVibrationPattern(account, previousId, currentId)
        memberMutePreferences.moveMemberMutes(account, previousId, currentId)
    }
}

/**
 * MDK can emit a cached retirement without a hint immediately before the successor arrives.
 * Coalesce arrivals during the first lookup, then retry only on a newly seen compatible group.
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

    /** Re-read a newly retired id even if the cached record has no successor metadata yet. */
    fun changed(
        record: AppGroupRecordFfi,
        previous: AppGroupRecordFfi?,
    ) {
        val id = record.groupIdHex
        if (previous == null && !record.reinitialized && pending.isNotEmpty()) {
            pending.filterValues { it.hint == null || it.hint == id }.forEach { (old, probe) ->
                request(old, probe)
            }
        }
        if (record.reinitialized && id !in verified) {
            val hint = record.successorGroupIdHex
            val probe = pending[id] ?: Pending(hint)
            if (id !in pending || (hint != null && hint != probe.hint)) {
                pending[id] = probe
                probe.hint = hint
                request(id, probe)
            }
        }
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
        memberMutePreferences.awaitReady()
        val modes = chatMutePreferences.state.value.notificationModes
        val modeIds = modes.keys.filter { it.substringBeforeLast('|') == owner }.map { it.substringAfterLast('|') }
        memberMutePreferences.groupIdsForAccount(owner) +
            conversationVibrationPreferences.groupIdsForAccount(owner) +
            conversationAlertPreferences.groupIdsForAccount(owner, knownIds) +
            modeIds
    }

/** A restart can skip retirement. Only compare ids against complete group snapshots, never a viewport. */
internal suspend fun ChatsController.restoreChatUpgrades(previous: Map<String, AppGroupRecordFfi>) {
    val owner = accountRef ?: return
    if (owner != appState.activeAccountRef) return
    val epoch = bindEpoch
    val runtime = appState.runtimeGeneration
    val current = groupRecordsById
    val candidates =
        withContext(Dispatchers.IO) {
            val choices = appState.chatPreferenceIds(owner, previous.keys + current.keys)
            (previous.keys + choices) - current.keys
        }
    for (id in candidates) {
        if (!isActiveBindEpoch(epoch) || accountRef != owner || appState.runtimeGeneration != runtime) break
        readChatUpgrade(id)
    }
}
