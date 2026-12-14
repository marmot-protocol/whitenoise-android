package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Namespace of every scoped setting key in the main `whitenoise` preferences; see [ScopedPreferenceKey]. */
internal const val SCOPED_SETTINGS_KEY_PREFIX = "ss1:"

/** One atomic change: [puts] are `ss1:` values, [removes] may also retire legacy keys in the same commit. */
internal data class ScopedSettingsEdit(
    val puts: Map<String, String> = emptyMap(),
    val removes: Set<String> = emptySet(),
)

/**
 * Device, account and chat setting values in the main preferences' `ss1:` namespace.
 *
 * Readers see only committed values: each edit runs under [commitMutex] (shared with the other host preference
 * writers), commits durably off Main, and publishes the new snapshot only after the commit succeeds. A failed commit
 * restores the previous values in memory, so the next reader of the raw preferences sees no half-applied edit.
 * Account cleanup, chat removal and legacy migration go through the same lock.
 */
internal class ScopedSettingsStore(
    private val preferences: SharedPreferences,
    private val commitMutex: Mutex,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val committed = MutableStateFlow(scopedValues(loadPreferences()))
    private var composeSnapshot by mutableStateOf(committed.value)
    private var composeLegacy by mutableStateOf(legacyValues(loadPreferences()))

    /** Committed `ss1:` values for flow observers. */
    val values: StateFlow<Map<String, String>> = committed.asStateFlow()

    /** Committed `ss1:` values; reading this in composition recomposes when an edit commits. */
    val snapshot: Map<String, String> get() = composeSnapshot

    /**
     * The other main preferences as of the same commit as [snapshot], so a legacy fallback never sees a key an import
     * is retiring before its marker publishes, or one a failed import put back.
     */
    val legacy: Map<String, *> get() = composeLegacy

    /** The value stored exactly at [at], or null when absent, malformed or not allowed there. */
    fun <T : Any> explicit(
        key: SettingKey<T>,
        at: SettingScope,
    ): T? = explicitIn(snapshot, key, at)

    /** The effective value of [key] at [at] from the committed snapshot. */
    fun <T : Any> resolve(
        key: SettingKey<T>,
        at: SettingScope,
    ): ResolvedSetting<T> = resolveSetting(key, at) { explicitIn(snapshot, key, it) }

    /** Emits the effective value of [key] at [at] whenever a commit changes it. */
    fun <T : Any> observe(
        key: SettingKey<T>,
        at: SettingScope,
    ): Flow<ResolvedSetting<T>> =
        values
            .map { values -> resolveSetting(key, at) { explicitIn(values, key, it) } }
            .distinctUntilChanged()

    /**
     * Stores an explicit [value] at [at], including one equal to the inherited value. Nothing is written once
     * [ownerLive] rejects the scope's owner under the lock, so a queued save cannot outlive its account's cleanup.
     */
    suspend fun <T : Any> set(
        key: SettingKey<T>,
        at: SettingScope,
        value: T,
        ownerLive: (SettingOwner) -> Boolean = { true },
    ): Result<Unit> {
        val stored = storedKey(key, at) ?: return Result.failure(IllegalArgumentException("unsupported scope"))
        return edit { _, _ ->
            ScopedSettingsEdit(puts = mapOf(stored to key.codec.encode(value)))
                .takeIf { at.owner?.let(ownerLive) != false }
        }
    }

    /** Removes the value stored at [at] so it inherits again; never touches parents or children. */
    suspend fun clear(
        key: SettingKey<*>,
        at: SettingScope,
    ): Result<Unit> {
        val stored = storedKey(key, at) ?: return Result.failure(IllegalArgumentException("unsupported scope"))
        return edit { _, _ -> ScopedSettingsEdit(removes = setOf(stored)) }
    }

    /** Distinct chats of [owner] holding an explicit valid value for any of [keys], equal-to-parent values included. */
    fun overrideCount(
        owner: SettingOwner,
        keys: Set<SettingKey<*>>,
    ): Int {
        val normalized = ScopedPreferenceKey.normalizedOwner(owner) ?: return 0
        val byId = keys.associateBy { it.id }
        return snapshot.entries
            .mapNotNullTo(mutableSetOf()) { (stored, value) ->
                val parsed = ScopedPreferenceKey.parse(stored)
                val scope = parsed?.scope as? SettingScope.Chat
                val key = parsed?.let { byId[it.settingId] }
                scope?.groupIdHex?.takeIf { scope.owner == normalized && key?.codec?.decode(value) != null }
            }.size
    }

    /** Removes every value of each owner [remove] accepts; device values and unrecognized keys stay. */
    suspend fun removeOwners(remove: (SettingOwner) -> Boolean): Result<Unit> =
        edit { snapshot, _ ->
            val removed =
                snapshot.keys.filterTo(mutableSetOf()) { ScopedPreferenceKey.parse(it)?.owner?.let(remove) == true }
            ScopedSettingsEdit(removes = removed).takeIf { removed.isNotEmpty() }
        }

    /** Removes every chat value for [groupIdHex] under account [label], whichever account ID it was bound to. */
    suspend fun removeChat(
        label: String,
        groupIdHex: String,
    ): Result<Unit> {
        val group = ScopedPreferenceKey.normalizedId(groupIdHex) ?: return Result.success(Unit)
        return edit { snapshot, _ ->
            val removed =
                snapshot.keys.filterTo(mutableSetOf()) { stored ->
                    val scope = ScopedPreferenceKey.parse(stored)?.scope as? SettingScope.Chat
                    scope != null && scope.owner.label == label && scope.groupIdHex == group
                }
            ScopedSettingsEdit(removes = removed).takeIf { removed.isNotEmpty() }
        }
    }

    /**
     * Runs one serialized transaction: [prepare] reads the committed `ss1:` snapshot and the raw preferences under the
     * lock and returns the edit, or null for nothing to do. The snapshot is published only after a durable commit.
     */
    suspend fun edit(
        prepare: (snapshot: Map<String, String>, raw: Map<String, *>) -> ScopedSettingsEdit?,
    ): Result<Unit> =
        commitMutex.withLock {
            withContext(NonCancellable + ioDispatcher) {
                val current = committed.value
                val raw = preferences.all
                val edit = runCatching { prepare(current, raw) }.getOrElse { return@withContext Result.failure(it) }
                when {
                    edit == null -> Result.success(Unit)
                    commit(edit, raw) ->
                        Result.success(Unit).also { publish(current - edit.removes + edit.puts, raw - edit.removes) }
                    else -> Result.failure(IllegalStateException("scoped settings not saved"))
                }
            }
        }

    private fun commit(
        edit: ScopedSettingsEdit,
        raw: Map<String, *>,
    ): Boolean {
        val saved =
            runCatching {
                preferences
                    .edit()
                    .apply {
                        edit.removes.forEach(::remove)
                        edit.puts.forEach { (key, value) -> putString(key, value) }
                    }.commit()
            }.getOrDefault(false)
        if (!saved) runCatching { restore((edit.removes + edit.puts.keys).associateWith(raw::get)) }
        return saved
    }

    /** SharedPreferences applies an edit to memory before a failed disk write reports it; put the old values back. */
    private fun restore(previous: Map<String, Any?>) {
        val editor = preferences.edit()
        previous.forEach { (key, value) ->
            when (value) {
                null -> editor.remove(key)
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
            }
        }
        editor.commit()
    }

    private fun publish(
        next: Map<String, String>,
        raw: Map<String, *>,
    ) {
        val scoped = next.filterKeys { it.startsWith(SCOPED_SETTINGS_KEY_PREFIX) }
        committed.value = scoped
        Snapshot.withMutableSnapshot {
            composeSnapshot = scoped
            composeLegacy = legacyValues(raw)
        }
    }

    private fun loadPreferences(): Map<String, *> =
        runCatching { preferences.all }.getOrDefault(emptyMap<String, Any?>())

    private fun scopedValues(raw: Map<String, *>): Map<String, String> =
        raw.entries
            .filter { (key, value) -> key.startsWith(SCOPED_SETTINGS_KEY_PREFIX) && value is String }
            .associate { (key, value) -> key to value as String }

    private fun legacyValues(raw: Map<String, *>): Map<String, *> =
        raw.filterKeys { !it.startsWith(SCOPED_SETTINGS_KEY_PREFIX) }

    private fun storedKey(
        key: SettingKey<*>,
        at: SettingScope,
    ): String? = ScopedPreferenceKey.encode(at, key.id)?.takeIf { at.level in key.allowedScopes }

    private fun <T : Any> explicitIn(
        values: Map<String, String>,
        key: SettingKey<T>,
        at: SettingScope,
    ): T? = storedKey(key, at)?.let(values::get)?.let(key.codec::decode)
}
