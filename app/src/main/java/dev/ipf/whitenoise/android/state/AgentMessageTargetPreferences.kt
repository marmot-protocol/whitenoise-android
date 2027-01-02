package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences

/** Local per-chat choice of which agent's mention the composer prepends to typed group messages. */
internal class AgentMessageTargetPreferences(
    private val preferences: SharedPreferences,
) {
    private val mutationLock = Any()

    /** The saved target of [accountRef]'s chat [groupIdHex]. */
    fun targetPubkeyHex(
        accountRef: String?,
        groupIdHex: String,
    ): String? {
        val key = chatKey(accountRef, groupIdHex) ?: return null
        return synchronized(mutationLock) {
            normalizedPubkeyHex(runCatching { preferences.getString(key, null) }.getOrNull())
        }
    }

    /** Saves [pubkeyHex] as the target of [accountRef]'s chat [groupIdHex], or clears it when null. */
    fun updateTarget(
        accountRef: String?,
        groupIdHex: String,
        pubkeyHex: String?,
    ) {
        val key = chatKey(accountRef, groupIdHex) ?: return
        val normalized = normalizedPubkeyHex(pubkeyHex)
        synchronized(mutationLock) {
            preferences
                .edit()
                .apply {
                    when {
                        pubkeyHex == null -> putString(key, CLEARED_TARGET)
                        normalized != null -> putString(key, normalized)
                        else -> remove(key)
                    }
                }.apply()
        }
    }

    fun clearGroup(
        accountRef: String?,
        groupIdHex: String,
    ) {
        val key = chatKey(accountRef, groupIdHex) ?: return
        synchronized(mutationLock) {
            if (normalizedPubkeyHex(preferences.all[key] as? String) != null) {
                preferences.edit().putString(key, CLEARED_TARGET).apply()
            }
        }
    }

    /** Removes the saved choice when the chat itself is removed. */
    fun removeGroup(
        accountRef: String?,
        groupIdHex: String,
    ) {
        val key = chatKey(accountRef, groupIdHex) ?: return
        synchronized(mutationLock) { preferences.edit().remove(key).apply() }
    }

    /** Moves a saved choice unless the successor already has a target or an explicit clear. */
    fun moveGroup(
        accountRef: String,
        previousId: String,
        currentId: String,
        stillCurrent: () -> Boolean = { true },
    ) {
        val oldKey = chatKey(accountRef, previousId) ?: return
        val newKey = chatKey(accountRef, currentId) ?: return
        if (oldKey == newKey) return
        synchronized(mutationLock) {
            if (!preferences.contains(oldKey)) return
            val stored = preferences.all[oldKey]
            val oldTarget = if (stored == CLEARED_TARGET) CLEARED_TARGET else normalizedPubkeyHex(stored as? String)
            val hasNew = preferences.contains(newKey)
            val editor = preferences.edit().remove(oldKey)
            if (!hasNew && oldTarget != null) editor.putString(newKey, oldTarget)
            if (!stillCurrent()) return
            if (!editor.commit()) {
                val previous = if (hasNew) mapOf(oldKey to stored) else mapOf(oldKey to stored, newKey to null)
                preferences.restoreScopedPreferenceValues(previous)
                error("agent message target move not saved")
            }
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
        internal const val CLEARED_TARGET = ""
        private const val HEX_PUBKEY_LENGTH = 64

        /** The saved target key of [accountRef]'s chat [groupIdHex], or null for a blank account or group ID. */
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

/** This app state's saved agent targets. */
internal val WhiteNoiseAppState.agentMessageTargetPreferences: AgentMessageTargetPreferences
    get() = runtimeMirrors.agentMessageTargets

/**
 * Saves or clears the toolbar at [at] and retires hidden Agent targets in the same commit, so a restart or failure
 * cannot keep a target after hiding its shortcut. Targets of accounts outside [currentOwners] follow the device. A
 * save does not wait for the legacy import, so a device toolbar it has yet to import still counts as shown.
 */
internal suspend fun ScopedSettingsStore.saveComposerToolbar(
    at: SettingScope,
    encoded: String?,
    currentOwners: () -> List<SettingOwner>,
): Result<Unit> {
    val key =
        ScopedPreferenceKey.encode(at, COMPOSER_TOOLBAR_SETTING.id)
            ?: return Result.failure(IllegalArgumentException("unsupported scope"))
    return edit { snapshot, raw ->
        val owners = currentOwners()
        if (at.owner?.let { ScopedPreferenceKey.normalizedOwner(it) in owners } == false) return@edit null
        val puts = if (encoded == null) emptyMap() else mapOf(key to encoded)
        val clears = if (encoded == null) setOf(key) else emptySet()
        val next = snapshot - clears + puts
        ScopedSettingsEdit(puts, clears + hiddenAgentTargets(raw, pendingDeviceImport(snapshot, raw) + next, owners))
    }
}

/** The device toolbar the legacy import has yet to write, which the composer already shows until it commits. */
private fun pendingDeviceImport(
    snapshot: Map<String, String>,
    raw: Map<String, *>,
): Map<String, String> {
    val migration = ComposerToolbarPreferences.migration
    val marker = ScopedPreferenceKey.encode(SettingScope.Device, migration.markerId)
    if (marker == null || marker in snapshot) return emptyMap()
    return migration.device(raw).values.filterKeys { it !in snapshot }
}

/** Finds target keys whose chat cannot use the Agent shortcut after the toolbar edit. */
private fun hiddenAgentTargets(
    raw: Map<String, *>,
    toolbarSnapshot: Map<String, String>,
    owners: List<SettingOwner>,
): Set<String> =
    raw.keys.filterTo(mutableSetOf()) { stored ->
        if (raw[stored] == AgentMessageTargetPreferences.CLEARED_TARGET) return@filterTo false
        val chat = agentTargetScope(stored, owners) ?: return@filterTo false
        val toolbar =
            resolveSetting(COMPOSER_TOOLBAR_SETTING, chat) { explicitIn(toolbarSnapshot, COMPOSER_TOOLBAR_SETTING, it) }
        ComposerShortcut.Agent !in toolbar.value.displayedShortcuts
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
