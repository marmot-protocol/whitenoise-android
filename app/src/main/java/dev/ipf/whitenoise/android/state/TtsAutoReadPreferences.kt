package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Global default and per-chat overrides for auto-reading the unread backlog on
 * open. Device-local UI state — never engine or shared group data.
 */
@Suppress("TooManyFunctions") // Cohesive preference store + migration.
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

    fun isConversationAutoRead(
        accountRef: String,
        groupIdHex: String,
    ): Boolean {
        val key = compositeKeyOrNull(accountRef, groupIdHex) ?: return false
        val snapshot = _state.value
        return resolveConversationAutoRead(snapshot.globalDefaultEnabled, snapshot.overrides[key])
    }

    fun overrideFor(
        accountRef: String,
        groupIdHex: String,
    ): TtsAutoReadOverride? {
        val key = compositeKeyOrNull(accountRef, groupIdHex) ?: return null
        return _state.value.overrides[key]
    }

    fun setGlobalDefaultEnabled(enabled: Boolean) {
        synchronized(mutationLock) {
            val current = _state.value
            if (current.globalDefaultEnabled == enabled) return
            publishLocked(current.copy(globalDefaultEnabled = enabled))
            preferences.edit().putBoolean(KEY_GLOBAL_DEFAULT, enabled).apply()
        }
    }

    fun setConversationOverride(
        accountRef: String,
        groupIdHex: String,
        override: TtsAutoReadOverride,
    ) {
        val key = compositeKeyOrNull(accountRef, groupIdHex) ?: return
        synchronized(mutationLock) {
            val current = _state.value
            if (current.overrides[key] == override) return
            val overrides = current.overrides.toMutableMap().apply { put(key, override) }
            publishLocked(current.copy(overrides = overrides))
            persistOverridesLocked(overrides)
        }
    }

    fun clearConversationOverride(
        accountRef: String,
        groupIdHex: String,
    ) {
        val key = compositeKeyOrNull(accountRef, groupIdHex) ?: return
        synchronized(mutationLock) {
            val current = _state.value
            if (!current.overrides.containsKey(key)) return
            val overrides = current.overrides - key
            publishLocked(current.copy(overrides = overrides))
            persistOverridesLocked(overrides)
        }
    }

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
            persistOverridesLocked(overrides, durable = true)
            publishLocked(current.copy(overrides = overrides))
        }
    }

    internal fun preferencesForTest(): SharedPreferences = preferences

    private fun loadStateLocked(): TtsAutoReadPreferenceState {
        synchronized(mutationLock) {
            migrateLegacyBinaryLockedIfNeeded()
            val globalDefault = preferences.getBoolean(KEY_GLOBAL_DEFAULT, false)
            val overrides = readOverridesLocked()
            return TtsAutoReadPreferenceState(globalDefaultEnabled = globalDefault, overrides = overrides)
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
                .mapNotNull { normalizeStoredKeyOrNull(it) }
        val offKeys =
            preferences
                .getStringSet(KEY_OVERRIDE_OFF, emptySet())
                .orEmpty()
                .mapNotNull { normalizeStoredKeyOrNull(it) }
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

    private fun normalizeStoredKeyOrNull(encoded: String): String? {
        val separator = encoded.indexOf('|')
        if (separator <= 0 || separator == encoded.lastIndex) return null
        return compositeKeyOrNull(
            encoded.substring(0, separator),
            encoded.substring(separator + 1),
        )
    }

    internal companion object {
        internal const val PREFERENCES_NAME = "whitenoise.tts_auto_read"
        internal const val KEY_LEGACY_ENABLED = "autoReadConversations"
        private const val KEY_GLOBAL_DEFAULT = "globalDefaultEnabled"
        private const val KEY_OVERRIDE_ON = "overrideOnConversations"
        private const val KEY_OVERRIDE_OFF = "overrideOffConversations"
        private const val KEY_LEGACY_MIGRATED = "legacyBinaryMigrated"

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
