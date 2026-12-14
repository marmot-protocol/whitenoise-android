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
    val generation = runtimeGeneration
    withContext(Dispatchers.IO) {
        chatMuteOwner.upgrades.prepare(this@prepareChatPreferences, owner, generation, incomingId, resolve)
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
        private val generation: Int,
    ) {
        var preferenceIds: Set<String> = emptySet()
        private val members = app.memberMutePreferences.state.value
        private val modes = app.chatMutePreferences.state.value
        private val alerts = app.conversationAlertPreferences.state.value
        private val vibration = app.conversationVibrationPreferences.state.value
        val checked = linkedSetOf<String>()

        /** Store snapshots are immutable and replaced on edits, so the common check is constant time. */
        fun current(
            app: WhiteNoiseAppState,
            runtime: Int,
        ): Boolean =
            generation == runtime &&
                members === app.memberMutePreferences.state.value &&
                modes === app.chatMutePreferences.state.value &&
                alerts === app.conversationAlertPreferences.state.value &&
                vibration === app.conversationVibrationPreferences.state.value
    }

    /** Never let an old runtime or a removed account migrate preferences from a suspended lookup. */
    suspend fun prepare(
        app: WhiteNoiseAppState,
        owner: String,
        generation: Int,
        incomingId: String,
        resolve: suspend (String, String) -> String?,
    ) {
        fun current(): Boolean {
            val signedIn = app.accounts.any { it.label == owner && !it.signedOut }
            return signedIn && app.runtimeGeneration == generation
        }

        mutex.withLock {
            sessions.keys.retainAll(
                app.accounts
                    .filterNot { it.signedOut }
                    .map { it.label }
                    .toSet(),
            )
            if (!current()) return@withLock
            val session =
                sessions[owner]?.takeIf { it.current(app, generation) }
                    ?: Session(app, generation).also {
                        it.preferenceIds = app.chatPreferenceIds(owner, listOf(incomingId))
                        sessions[owner] = it
                    }
            if (incomingId in session.checked || session.preferenceIds.isEmpty()) return@withLock
            var complete = true
            for (id in session.preferenceIds) {
                if (id.equals(incomingId, ignoreCase = true)) continue
                val result = runCatchingCancellable { resolve(owner, id) }
                if (!current()) return@withLock
                if (result.isFailure) complete = false
                if (incomingId.equals(result.getOrNull(), ignoreCase = true)) {
                    app.moveChatPreferences(owner, id, incomingId)
                }
            }
            if (complete) {
                session.checked += incomingId
                if (session.checked.size > MAX_CHECKED_CHATS) session.checked.remove(session.checked.first())
            }
        }
    }

    private companion object {
        const val MAX_CHECKED_CHATS = 256
    }
}
