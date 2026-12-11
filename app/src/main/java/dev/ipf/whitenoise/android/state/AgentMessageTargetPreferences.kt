package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import java.util.Locale
import java.util.WeakHashMap

/**
 * Local per-chat choice: which agent's mention the composer prepends to typed group messages until the viewer
 * clears it or picks another agent. Stored per account and group on this device; nothing here reaches the group until
 * a message is sent.
 */
internal class AgentMessageTargetPreferences(
    private val preferences: SharedPreferences,
) {
    /** The normalized lowercase 64-hex pubkey targeted in this chat, or null when messages are sent as typed. */
    fun targetPubkeyHex(
        accountRef: String?,
        groupIdHex: String,
    ): String? {
        val key = chatKey(accountRef, groupIdHex) ?: return null
        val stored = runCatching { preferences.getString(key, null) }.getOrNull()
        return normalizedPubkeyHex(stored)
    }

    /** Persists [pubkeyHex] for this chat, or removes the choice when [pubkeyHex] is null or invalid. */
    fun updateTarget(
        accountRef: String?,
        groupIdHex: String,
        pubkeyHex: String?,
    ) {
        val key = chatKey(accountRef, groupIdHex) ?: return
        val normalized = normalizedPubkeyHex(pubkeyHex)
        val edit = preferences.edit()
        if (normalized == null) edit.remove(key) else edit.putString(key, normalized)
        edit.apply()
    }

    /** Clears any stored target for this chat, as when the group is locally removed. */
    fun clearGroup(
        accountRef: String?,
        groupIdHex: String,
    ) = updateTarget(accountRef, groupIdHex, pubkeyHex = null)

    companion object {
        /** Per-chat keys: the prefix, the account, then the group; removed with the account. */
        internal const val CHAT_KEY_PREFIX = "agent_message_target_chat:"

        private const val HEX_PUBKEY_LENGTH = 64

        fun chatKey(
            accountRef: String?,
            groupIdHex: String,
        ): String? {
            val account = LongMessageCollapsePreferences.normalizedAccountRef(accountRef)
            val group = LongMessageCollapsePreferences.normalizedGroupId(groupIdHex)
            return if (account != null && group != null) "$CHAT_KEY_PREFIX$account:$group" else null
        }

        internal fun normalizedPubkeyHex(pubkeyHex: String?): String? {
            val trimmed = pubkeyHex?.trim()?.lowercase(Locale.ROOT) ?: return null
            val valid = trimmed.length == HEX_PUBKEY_LENGTH && trimmed.all { it in '0'..'9' || it in 'a'..'f' }
            return trimmed.takeIf { valid }
        }

        /** Drops every stored agent target across all chats, as when the viewer unpins the Agent shortcut. */
        internal fun clearAll(preferences: SharedPreferences) {
            val keys = preferences.all.keys.filter { it.startsWith(CHAT_KEY_PREFIX) }
            if (keys.isEmpty()) return
            val edit = preferences.edit()
            keys.forEach(edit::remove)
            edit.apply()
        }
    }
}

private val agentMessageTargetHolders = WeakHashMap<WhiteNoiseAppState, AgentMessageTargetPreferences>()

/** One shared agent-target preference store per app state. */
internal val WhiteNoiseAppState.agentMessageTargetPreferences: AgentMessageTargetPreferences
    get() =
        synchronized(agentMessageTargetHolders) {
            agentMessageTargetHolders.getOrPut(this) { AgentMessageTargetPreferences(preferences) }
        }
