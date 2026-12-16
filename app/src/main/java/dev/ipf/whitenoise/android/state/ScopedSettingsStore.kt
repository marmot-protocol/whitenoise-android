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

/**
 * One atomic change: [puts] are `ss1:` values, [removes] may also retire legacy keys in the same commit, and
 * [legacyPuts] rewrites pending legacy values with their stored type, such as when a chat moves to its successor.
 * An empty edit only refreshes the view, after a separate legacy file has changed.
 */
internal data class ScopedSettingsEdit(
    val puts: Map<String, String> = emptyMap(),
    val removes: Set<String> = emptySet(),
    val legacyPuts: Map<String, Any> = emptyMap(),
)

/** Builds one store edit from the committed `ss1:` snapshot and the raw preferences, or null for nothing to do. */
internal typealias ScopedSettingsPrepare = (snapshot: Map<String, String>, raw: Map<String, *>) -> ScopedSettingsEdit?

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
    openLegacyFiles: () -> Map<String, SharedPreferences> = { emptyMap() },
) {
    // Separate legacy files open on first use, so building the store on Main before the first frame reads none.
    private val legacyFiles by lazy(openLegacyFiles)
    private var composeView by mutableStateOf(preferenceView())
    private val committed = MutableStateFlow(composeView.scoped)

    /**
     * Keeps fire-and-forget saves in the order they were requested. Callers take it on their own thread before [edit]
     * moves to IO, where two queued edits could otherwise reach [commitMutex] in either order.
     */
    val saveOrder = Mutex()

    /** Committed `ss1:` values for flow observers. */
    val values: StateFlow<Map<String, String>> = committed.asStateFlow()

    /**
     * The committed `ss1:` values and the other main preferences of the same commit, published as one state, so a
     * reader that takes it once never pairs a new value with a legacy key the same commit retired. Reading this in
     * composition recomposes when an edit commits.
     */
    val view: ScopedSettingsView get() = composeView

    /** Committed `ss1:` values; reading this in composition recomposes when an edit commits. */
    val snapshot: Map<String, String> get() = composeView.scoped

    /**
     * The other main preferences as of the same commit as [snapshot], so a legacy fallback never sees a key an import
     * is retiring before its marker publishes, or one a failed import put back.
     */
    val legacy: Map<String, *> get() = composeView.legacy

    /** The value stored exactly at [at], or null when absent, malformed or not allowed there. */
    fun <T : Any> explicit(
        key: SettingKey<T>,
        at: SettingScope,
    ): T? = view.explicit(key, at)

    /** The effective value of [key] at [at], with every scope read from one committed view. */
    fun <T : Any> resolve(
        key: SettingKey<T>,
        at: SettingScope,
    ): ResolvedSetting<T> {
        val current = view
        return resolveSetting(key, at) { current.explicit(key, it) }
    }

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

    /**
     * Runs one serialized transaction: [prepare] reads the committed `ss1:` snapshot and the raw preferences under the
     * lock and returns the edit, or null for nothing to do. The snapshot is published only after a durable commit.
     * The lock is taken and released off Main, so account cleanup blocking on it never waits for a busy Main thread.
     */
    suspend fun edit(prepare: ScopedSettingsPrepare): Result<Unit> =
        withContext(ioDispatcher) {
            commitMutex.withLock { commitEdit(prepare) }
        }

    /** Prepares and commits one edit under the lock; cancellation never leaves a commit half-published. */
    private suspend fun commitEdit(prepare: ScopedSettingsPrepare): Result<Unit> =
        withContext(NonCancellable) {
            // Captures the startup view's legacy file snapshot before this edit can retire any of its keys.
            composeView.legacyFiles
            val current = committed.value
            val raw = preferences.all
            val edit = runCatching { prepare(current, raw) }.getOrElse { return@withContext Result.failure(it) }
            when {
                edit == null -> Result.success(Unit)
                commit(edit, raw) ->
                    Result.success(Unit).also {
                        publish(current - edit.removes + edit.puts, raw - edit.removes + edit.legacyPuts)
                    }
                else -> Result.failure(IllegalStateException("scoped settings not saved"))
            }
        }

    /** Writes [edit] durably, restoring the previous [raw] values in memory when the disk write fails. */
    private fun commit(
        edit: ScopedSettingsEdit,
        raw: Map<String, *>,
    ): Boolean {
        if (edit.puts.isEmpty() && edit.removes.isEmpty() && edit.legacyPuts.isEmpty()) return true
        val saved =
            runCatching {
                preferences
                    .edit()
                    .apply {
                        edit.removes.forEach(::remove)
                        edit.puts.forEach { (key, value) -> putString(key, value) }
                        edit.legacyPuts.forEach { (key, value) -> putTyped(key, value) }
                    }.commit()
            }.getOrDefault(false)
        val touched = edit.removes + edit.puts.keys + edit.legacyPuts.keys
        if (!saved) runCatching { preferences.restoreScopedPreferenceValues(touched.associateWith(raw::get)) }
        return saved
    }

    /** Publishes the values of a durable commit to flow observers and, as one view, to Compose readers. */
    private fun publish(
        next: Map<String, String>,
        raw: Map<String, *>,
    ) {
        val scoped = next.filterKeys { it.startsWith(SCOPED_SETTINGS_KEY_PREFIX) }
        val legacy = legacyValues(raw)
        val separate = legacyFiles.readLegacyFiles()
        val current = composeView
        if (current.scoped == scoped && current.legacy == legacy && current.legacyFiles == separate) return
        val published = ScopedSettingsView(scoped, legacy, lazyOf(separate))
        Snapshot.withMutableSnapshot { composeView = published }
        // Auto-read observers resolve from the Compose state as soon as the flow wakes them.
        committed.value = published.scoped
    }

    /** Every main preference, or none when the file cannot be read. */
    private fun loadPreferences(): Map<String, *> {
        val loaded = runCatching { preferences.all }
        return loaded.getOrDefault(emptyMap<String, Any?>())
    }

    /** The initial view of canonical and legacy values read from disk. */
    private fun preferenceView(): ScopedSettingsView {
        val raw = loadPreferences()
        return ScopedSettingsView(scopedValues(raw), legacyValues(raw), lazy { legacyFiles.readLegacyFiles() })
    }
}

/** Copies raw legacy preferences so an older view can still resolve values after their keys are retired. */
private fun Map<String, SharedPreferences>.readLegacyFiles(): Map<String, Map<String, *>> =
    mapValues { (_, preferences) -> runCatching { preferences.all }.getOrNull().orEmpty() }

/** Writes [value] with its own preference type; other types are not stored in the main preferences. */
private fun SharedPreferences.Editor.putTyped(
    key: String,
    value: Any,
) {
    when (value) {
        is String -> putString(key, value)
        is Boolean -> putBoolean(key, value)
        is Int -> putInt(key, value)
        is Long -> putLong(key, value)
        is Float -> putFloat(key, value)
        is Set<*> -> putStringSet(key, value.filterIsInstance<String>().toSet())
    }
}

/** SharedPreferences updates its memory copy before reporting a failed disk write; put the [previous] values back. */
internal fun SharedPreferences.restoreScopedPreferenceValues(previous: Map<String, Any?>) {
    val editor = edit()
    previous.forEach { (key, value) -> if (value == null) editor.remove(key) else editor.putTyped(key, value) }
    editor.commit()
}

/** The `ss1:` string values among [raw]. */
private fun scopedValues(raw: Map<String, *>): Map<String, String> =
    raw.entries
        .filter { (key, value) -> key.startsWith(SCOPED_SETTINGS_KEY_PREFIX) && value is String }
        .associate { (key, value) -> key to value as String }

/** Every main preference in [raw] outside the `ss1:` namespace. */
private fun legacyValues(raw: Map<String, *>): Map<String, *> {
    val scoped = SCOPED_SETTINGS_KEY_PREFIX
    return raw.filterKeys { !it.startsWith(scoped) }
}

/** The stored key of [key] at [at], or null when the scope is malformed or not allowed for [key]. */
private fun storedKey(
    key: SettingKey<*>,
    at: SettingScope,
): String? = ScopedPreferenceKey.encode(at, key.id)?.takeIf { at.level in key.allowedScopes }

/** The decoded value of [key] stored exactly at [at] in [values]. */
internal fun <T : Any> explicitIn(
    values: Map<String, String>,
    key: SettingKey<T>,
    at: SettingScope,
): T? = storedKey(key, at)?.let(values::get)?.let(key.codec::decode)
