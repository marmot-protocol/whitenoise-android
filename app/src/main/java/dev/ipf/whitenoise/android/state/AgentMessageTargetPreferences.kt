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
            val prefix = accountPrefix(accountRef)
            val group = normalizedLowerHex(groupIdHex)
            return if (prefix != null && group != null) "$prefix$group" else null
        }

        /** The start of every saved target key of [accountRef]'s chats, or null for a blank account. */
        fun accountPrefix(accountRef: String?): String? = normalizedTrimmed(accountRef)?.let { "$CHAT_KEY_PREFIX$it:" }

        internal fun normalizedPubkeyHex(pubkeyHex: String?): String? =
            normalizedLowerHex(pubkeyHex)?.takeIf {
                it.length == HEX_PUBKEY_LENGTH && it.all { c -> c in '0'..'9' || c in 'a'..'f' }
            }
    }
}

private val agentMessageTargetHolders = WeakHashMap<WhiteNoiseAppState, AgentMessageTargetPreferences>()

internal val WhiteNoiseAppState.agentMessageTargetPreferences: AgentMessageTargetPreferences
    get() =
        synchronized(agentMessageTargetHolders) {
            agentMessageTargetHolders.getOrPut(this) { AgentMessageTargetPreferences(preferences) }
        }

/**
 * Drops the saved Agent target of every chat whose composer toolbar no longer shows the Agent shortcut, so adding it
 * back later starts without a target the user had stopped seeing. A target of an account that is not loaded follows
 * the device toolbar.
 */
internal suspend fun WhiteNoiseAppState.dropHiddenAgentTargets(): Result<Unit> {
    val owners = accounts.mapNotNull { settingOwner(it.label) }
    return scopedSettings.edit { snapshot, raw ->
        val hidden =
            raw.keys.filterTo(mutableSetOf()) { stored ->
                val chat = agentTargetScope(stored, owners) ?: return@filterTo false
                val toolbar = resolveSetting(COMPOSER_TOOLBAR_SETTING, chat) { storedToolbar(snapshot, it) }.value
                ComposerShortcut.Agent !in toolbar.displayedShortcuts
            }
        ScopedSettingsEdit(removes = hidden).takeIf { hidden.isNotEmpty() }
    }
}

/** The chat a saved Agent target key belongs to, the device when its account is not loaded, or null for other keys. */
private fun agentTargetScope(
    stored: String,
    owners: List<SettingOwner>,
): SettingScope? {
    if (!stored.startsWith(AgentMessageTargetPreferences.CHAT_KEY_PREFIX)) return null
    val owner =
        owners
            .mapNotNull { owner -> AgentMessageTargetPreferences.accountPrefix(owner.label)?.let { owner to it } }
            .filter { (_, prefix) -> stored.startsWith(prefix) }
            .maxByOrNull { (_, prefix) -> prefix.length }
    return owner?.let { (it, prefix) -> SettingScope.Chat(it, stored.removePrefix(prefix)) } ?: SettingScope.Device
}

/** Reads the explicit toolbar at [at] from the snapshot held by the target cleanup commit. */
private fun storedToolbar(
    snapshot: Map<String, String>,
    at: SettingScope,
): ComposerToolbarSettings? {
    val stored = ScopedPreferenceKey.encode(at, COMPOSER_TOOLBAR_SETTING.id)
    return stored?.let(snapshot::get)?.let(ComposerToolbarCodec::decode)
}
