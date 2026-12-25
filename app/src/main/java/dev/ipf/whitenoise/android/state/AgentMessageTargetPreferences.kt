package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import java.util.WeakHashMap

/** Local per-chat choice of which agent's mention the composer prepends to typed group messages. */
internal class AgentMessageTargetPreferences(
    private val preferences: SharedPreferences,
) {
    private val mutationLock = Any()

    // Snapshot state read with every target, so a composition that reads a target, such as a held Send's owner, sees
    // each saved change.
    private var revision by mutableLongStateOf(0L)

    /** The saved target of [accountRef]'s chat [groupIdHex], read so that a composition sees later changes. */
    fun targetPubkeyHex(
        accountRef: String?,
        groupIdHex: String,
    ): String? {
        val key = chatKey(accountRef, groupIdHex) ?: return null
        revision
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
            preferences.edit().apply { if (normalized == null) remove(key) else putString(key, normalized) }.apply()
        }
        revision += 1L
    }

    fun clearGroup(
        accountRef: String?,
        groupIdHex: String,
    ) = updateTarget(accountRef, groupIdHex, pubkeyHex = null)

    /** Moves a saved target from chat [previousId] to [currentId] unless that chat already has one. */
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
        revision += 1L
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

private val agentMessageTargetHolders = WeakHashMap<WhiteNoiseAppState, AgentMessageTargetPreferences>()

internal val WhiteNoiseAppState.agentMessageTargetPreferences: AgentMessageTargetPreferences
    get() =
        synchronized(agentMessageTargetHolders) {
            agentMessageTargetHolders.getOrPut(this) { AgentMessageTargetPreferences(preferences) }
        }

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
