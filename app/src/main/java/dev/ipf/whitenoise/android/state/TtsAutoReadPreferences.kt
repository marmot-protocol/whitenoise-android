package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The legacy auto-read file: a device default and each chat's On or Off, keyed `<trimmedAccount>|<lowercaseGroupId>`.
 * [migration] imports it into [TTS_AUTO_READ_SETTING]; this class keeps its chat records moving with chat upgrades and
 * removes them with their account until then.
 */
class TtsAutoReadPreferences(
    context: Context,
    providedPreferences: SharedPreferences? = null,
) {
    // Opened on first use as well: opening a file starts its load, and app state is built before the first frame.
    private val preferences by lazy {
        providedPreferences ?: context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    }

    private val mutationLock = Any()

    // Read on first use: app state is built on the main thread before the first frame, which never shows this. The
    // load takes the mutation lock, so it shares that lock rather than a second one a writer could invert.
    private val _state by lazy(mutationLock) { MutableStateFlow(loadStateLocked()) }
    val state: StateFlow<TtsAutoReadPreferenceState> by lazy { _state.asStateFlow() }

    /** Drops the overrides of every trimmed account label [removeAccount] accepts, publishing only once saved. */
    internal fun removeAccounts(removeAccount: (String) -> Boolean) {
        synchronized(mutationLock) {
            val current = _state.value
            val overrides = current.overrides.filterKeys { key -> !removeAccount(key.substringBeforeLast('|')) }
            if (overrides.size == current.overrides.size) return
            persistOverridesLocked(overrides, durable = true)
            publishLocked(current.copy(overrides = overrides))
        }
    }

    /** Retain explicit OFF as well as ON, and prefer a choice made after the upgrade. */
    internal fun moveConversationOverride(
        accountRef: String,
        previousId: String,
        currentId: String,
        stillCurrent: () -> Boolean = { true },
    ) {
        val old = compositeKeyOrNull(accountRef, previousId)
        val head = compositeKeyOrNull(accountRef, currentId)
        if (old == null || head == null || old == head) return
        synchronized(mutationLock) {
            val current = _state.value
            val choice = current.overrides[old] ?: return
            val overrides = current.overrides.toMutableMap()
            overrides.remove(old)
            overrides.putIfAbsent(head, choice)
            if (!stillCurrent()) return
            persistOverridesLocked(overrides, durable = true)
            publishLocked(current.copy(overrides = overrides))
        }
    }

    internal fun preferencesForTest(): SharedPreferences = preferences

    private fun loadStateLocked(): TtsAutoReadPreferenceState {
        synchronized(mutationLock) {
            migrateLegacyBinaryLockedIfNeeded()
            return TtsAutoReadPreferenceState(overrides = readOverridesLocked())
        }
    }

    private fun migrateLegacyBinaryLockedIfNeeded() {
        if (preferences.getBoolean(KEY_LEGACY_MIGRATED, false)) return
        val legacy = preferences.getStringSet(KEY_LEGACY_ENABLED, null)
        if (legacy == null) {
            preferences.edit().putBoolean(KEY_LEGACY_MIGRATED, true).apply()
            return
        }
        val migratedKeys = legacy.mapNotNull(::normalizeStoredKeyOrNull)
        val edit = preferences.edit()
        if (migratedKeys.isNotEmpty()) {
            val merged = readOverridesLocked().toMutableMap()
            migratedKeys.forEach { key -> merged.putIfAbsent(key, TtsAutoReadOverride.ON) }
            edit.putStringSet(
                KEY_OVERRIDE_ON,
                merged.filterValues { it == TtsAutoReadOverride.ON }.keys,
            )
            edit.putStringSet(
                KEY_OVERRIDE_OFF,
                merged.filterValues { it == TtsAutoReadOverride.OFF }.keys,
            )
        }
        edit.remove(KEY_LEGACY_ENABLED)
        edit.putBoolean(KEY_LEGACY_MIGRATED, true)
        edit.apply()
    }

    private fun readOverridesLocked(): Map<String, TtsAutoReadOverride> {
        val onKeys =
            preferences
                .getStringSet(KEY_OVERRIDE_ON, emptySet())
                .orEmpty()
                .mapNotNull(::normalizeStoredKeyOrNull)
        val offKeys =
            preferences
                .getStringSet(KEY_OVERRIDE_OFF, emptySet())
                .orEmpty()
                .mapNotNull(::normalizeStoredKeyOrNull)
        return buildMap {
            onKeys.forEach { put(it, TtsAutoReadOverride.ON) }
            // Corrupt prefs with the same key in both sets: OFF wins.
            offKeys.forEach { put(it, TtsAutoReadOverride.OFF) }
        }
    }

    private fun publishLocked(state: TtsAutoReadPreferenceState) {
        _state.value = state
    }

    private fun persistOverridesLocked(
        overrides: Map<String, TtsAutoReadOverride>,
        durable: Boolean = false,
    ) {
        val onKeys = overrides.filterValues { it == TtsAutoReadOverride.ON }.keys
        val offKeys = overrides.filterValues { it == TtsAutoReadOverride.OFF }.keys
        val editor =
            preferences
                .edit()
                .putStringSet(KEY_OVERRIDE_ON, onKeys)
                .putStringSet(KEY_OVERRIDE_OFF, offKeys)
        if (durable) check(editor.commit()) { "auto-read cleanup not saved" } else editor.apply()
    }

    internal companion object {
        internal const val PREFERENCES_NAME = "whitenoise.tts_auto_read"
        internal const val KEY_LEGACY_ENABLED = "autoReadConversations"
        internal const val KEY_GLOBAL_DEFAULT = "globalDefaultEnabled"
        private const val KEY_OVERRIDE_ON = "overrideOnConversations"
        private const val KEY_OVERRIDE_OFF = "overrideOffConversations"
        private const val KEY_LEGACY_MIGRATED = "legacyBinaryMigrated"

        /**
         * Imports the device default, retired from the file once imported, and each account's chat choices. The chat
         * sets hold every account's records, so they stay until their account is removed; the marker keeps them unread.
         */
        internal val migration =
            ScopedSettingsMigration(
                markerId = "migration.tts_auto_read",
                device = ::importDevice,
                owner = { raw, owner, _ -> importOwner(raw, owner) },
                legacyFile = PREFERENCES_NAME,
            )

        /** Moves the legacy device default into the scoped store and retires the old key. */
        private fun importDevice(raw: Map<String, *>): LegacyImport {
            val enabled = raw[KEY_GLOBAL_DEFAULT] as? Boolean
            val key = ScopedPreferenceKey.encode(SettingScope.Device, TTS_AUTO_READ_SETTING.id)
            if (enabled == null || key == null) return LegacyImport()
            return LegacyImport(mapOf(key to BooleanSettingCodec.encode(enabled)), retire = setOf(KEY_GLOBAL_DEFAULT))
        }

        /** [owner]'s chat choices: every record under the account label it trims to, as earlier versions read them. */
        private fun importOwner(
            raw: Map<String, *>,
            owner: SettingOwner,
        ): LegacyImport {
            val account = owner.label.trim()
            val values =
                legacyChoices(raw).entries.mapNotNull { (key, on) ->
                    val group = key.takeIf { it.substringBeforeLast('|') == account }?.substringAfterLast('|')
                    val chat = group?.let { SettingScope.Chat(owner, it) }
                    chat
                        ?.let { ScopedPreferenceKey.encode(it, TTS_AUTO_READ_SETTING.id) }
                        ?.let { it to BooleanSettingCodec.encode(on) }
                }
            return LegacyImport(values.toMap())
        }

        /** Every chat choice: the oldest format's chats as On unless converted, then the On and Off sets; Off wins. */
        private fun legacyChoices(raw: Map<String, *>): Map<String, Boolean> =
            buildMap {
                if (raw[KEY_LEGACY_MIGRATED] != true) stringSet(raw, KEY_LEGACY_ENABLED).forEach { put(it, true) }
                stringSet(raw, KEY_OVERRIDE_ON).forEach { put(it, true) }
                stringSet(raw, KEY_OVERRIDE_OFF).forEach { put(it, false) }
            }

        /** Reads the valid normalized chat keys from one legacy set. */
        private fun stringSet(
            raw: Map<String, *>,
            key: String,
        ): List<String> {
            val stored = (raw[key] as? Set<*>).orEmpty().filterIsInstance<String>()
            return stored.mapNotNull(::normalizeStoredKeyOrNull)
        }

        private fun normalizeStoredKeyOrNull(encoded: String): String? {
            val separator = encoded.indexOf('|')
            if (separator <= 0 || separator == encoded.lastIndex) return null
            return compositeKeyOrNull(encoded.substring(0, separator), encoded.substring(separator + 1))
        }

        fun compositeKeyOrNull(
            accountRef: String,
            groupIdHex: String,
        ): String? {
            val account = accountRef.trim()
            val group = groupIdHex.trim().lowercase()
            return if (account.isEmpty() || group.isEmpty()) null else "$account|$group"
        }
    }
}
