package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A push can start a headless process or belong to a signed-in account with no chat list.
 * Read only keyed rows for chats with device-specific choices before checking notification eligibility.
 * Never derive a redirect from sender identity, matching names or hints.
 */
internal suspend fun WhiteNoiseAppState.prepareChatPreferences(
    owner: String,
    incomingId: String,
    resolve: suspend (String, String) -> String? = { account, previous ->
        marmotIo { presentedChatListRow(account, previous)?.row?.groupIdHex }
    },
) {
    val identity = chatUpgradeOwner(owner) ?: return
    withContext(Dispatchers.IO) {
        chatMuteOwner.upgrades.prepare(this@prepareChatPreferences, identity, incomingId, resolve)
    }
}

/**
 * A single notification receiver owns this cache. A new account, runtime or immutable settings
 * snapshot invalidates it. Concurrent posts share one lookup, and subsequent messages in the
 * same chat need no native calls. Bound the cache independently of account size.
 */
internal class NotificationChatUpgrades {
    private val mutex = Mutex()
    private val sessions = mutableMapOf<String, Session>()

    private class Session(
        app: WhiteNoiseAppState,
        val identity: ChatUpgradeOwner,
    ) {
        var preferenceIds: Set<String> = emptySet()
        private val members = app.memberMutePreferences.state.value
        private val modes = app.chatMutePreferences.state.value
        private val alerts = app.conversationAlertPreferences.state.value
        private val vibration = app.conversationVibrationPreferences.state.value
        private val checked = linkedSetOf<String>()

        /** Store snapshots are immutable and replaced on edits, so the common check is constant time. */
        fun current(app: WhiteNoiseAppState): Boolean =
            identity == app.chatUpgradeOwner(identity.label) &&
                members === app.memberMutePreferences.state.value &&
                modes === app.chatMutePreferences.state.value &&
                alerts === app.conversationAlertPreferences.state.value &&
                vibration === app.conversationVibrationPreferences.state.value

        /** Cache a completed lookup only while every result still belongs to this signed-in account. */
        suspend fun reconcile(
            app: WhiteNoiseAppState,
            incomingId: String,
            resolve: suspend (String, String) -> String?,
        ) {
            if (incomingId in checked || preferenceIds.isEmpty() || !current(app)) return
            var complete = true
            for (id in preferenceIds) {
                if (id.equals(incomingId, ignoreCase = true)) continue
                val result = runCatchingCancellable { resolve(identity.label, id) }
                if (app.chatUpgradeOwner(identity.label) != identity) return
                if (result.isFailure) complete = false
                if (incomingId.equals(result.getOrNull(), ignoreCase = true)) {
                    app.moveChatPreferences(identity, id, incomingId)
                }
            }
            if (complete) {
                checked += incomingId
                if (checked.size > MAX_CHECKED_CHATS) checked.remove(checked.first())
            }
        }
    }

    /** Never let an old runtime or a removed account migrate preferences from a suspended lookup. */
    suspend fun prepare(
        app: WhiteNoiseAppState,
        identity: ChatUpgradeOwner,
        incomingId: String,
        resolve: suspend (String, String) -> String?,
    ) {
        mutex.withLock {
            val signedIn = app.accounts.filterNot { it.signedOut }.mapTo(hashSetOf()) { it.label }
            sessions.keys.retainAll(signedIn)
            val owner = identity.label
            if (app.chatUpgradeOwner(owner) != identity) return@withLock
            val session =
                sessions[owner]?.takeIf { it.current(app) }
                    ?: Session(app, identity).also {
                        it.preferenceIds = app.chatPreferenceIds(owner, listOf(incomingId))
                        sessions[owner] = it
                    }
            session.reconcile(app, incomingId, resolve)
        }
    }

    private companion object {
        const val MAX_CHECKED_CHATS = 256
    }
}
