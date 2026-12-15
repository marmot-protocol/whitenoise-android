package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import java.util.WeakHashMap

/** Local per-chat choice of which agent's mention the composer prepends to typed group messages. */
internal class AgentMessageTargetPreferences(
    private val preferences: SharedPreferences,
) {
    private val mutationLock = Any()

    fun targetPubkeyHex(
        accountRef: String?,
        groupIdHex: String,
    ): String? {
        val key = chatKey(accountRef, groupIdHex) ?: return null
        return synchronized(mutationLock) {
            normalizedPubkeyHex(runCatching { preferences.getString(key, null) }.getOrNull())
        }
    }

    fun updateTarget(
        accountRef: String?,
        groupIdHex: String,
        pubkeyHex: String?,
    ) {
        val key = chatKey(accountRef, groupIdHex) ?: return
        val normalized = normalizedPubkeyHex(pubkeyHex)
        synchronized(mutationLock) {
            preferences.edit().apply { if (normalized == null) remove(key) else putString(key, normalized) }.apply()
        }
    }

    fun clearGroup(
        accountRef: String?,
        groupIdHex: String,
    ) = updateTarget(accountRef, groupIdHex, pubkeyHex = null)

    fun moveGroup(
        accountRef: String,
        previousId: String,
        currentId: String,
    ) {
        val oldKey = chatKey(accountRef, previousId)
        val newKey = chatKey(accountRef, currentId)
        val movable = oldKey != null && newKey != null && oldKey != newKey
        if (!movable) return
        synchronized(mutationLock) {
            if (!preferences.contains(oldKey)) return
            val oldTarget = normalizedPubkeyHex(runCatching { preferences.getString(oldKey, null) }.getOrNull())
            val hasNew = preferences.contains(newKey)
            val editor = preferences.edit().remove(oldKey)
            if (!hasNew && oldTarget != null) editor.putString(newKey, oldTarget)
            check(editor.commit()) { "agent message target move not saved" }
        }
    }

    fun chatGroupIds(accountRef: String?): Set<String> {
        val account = normalizedTrimmed(accountRef) ?: return emptySet()
        val prefix = "$CHAT_KEY_PREFIX$account:"
        return synchronized(mutationLock) {
            preferences.all.keys
                .filter { it.startsWith(prefix) }
                .mapNotNullTo(mutableSetOf()) { normalizedLowerHex(it.removePrefix(prefix)) }
        }
    }

    companion object {
        internal const val CHAT_KEY_PREFIX = "agent_message_target_chat:"
        private const val HEX_PUBKEY_LENGTH = 64

        fun chatKey(
            accountRef: String?,
            groupIdHex: String,
        ): String? {
            val account = normalizedTrimmed(accountRef)
            val group = normalizedLowerHex(groupIdHex)
            return if (account != null && group != null) "$CHAT_KEY_PREFIX$account:$group" else null
        }

        internal fun normalizedPubkeyHex(pubkeyHex: String?): String? =
            normalizedLowerHex(pubkeyHex)?.takeIf {
                it.length == HEX_PUBKEY_LENGTH && it.all { c -> c in '0'..'9' || c in 'a'..'f' }
            }

        internal fun clearAll(preferences: SharedPreferences) {
            val keys = preferences.all.keys.filter { it.startsWith(CHAT_KEY_PREFIX) }
            if (keys.isEmpty()) return
            preferences.edit().apply { keys.forEach(::remove) }.apply()
        }
    }
}

private val agentMessageTargetHolders = WeakHashMap<WhiteNoiseAppState, AgentMessageTargetPreferences>()

internal val WhiteNoiseAppState.agentMessageTargetPreferences: AgentMessageTargetPreferences
    get() =
        synchronized(agentMessageTargetHolders) {
            agentMessageTargetHolders.getOrPut(this) { AgentMessageTargetPreferences(preferences) }
        }
