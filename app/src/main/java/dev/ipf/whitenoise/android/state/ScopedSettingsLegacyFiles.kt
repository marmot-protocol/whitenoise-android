package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.sync.Mutex

/** Creates the settings store with the legacy files it must publish alongside canonical values. */
internal fun createScopedSettingsStore(
    preferences: SharedPreferences,
    commitMutex: Mutex,
    context: Context,
): ScopedSettingsStore {
    val appContext = context.applicationContext ?: context
    return ScopedSettingsStore(preferences, commitMutex) {
        SCOPED_SETTINGS_MIGRATIONS.values
            .distinct()
            .mapNotNull { migration ->
                val name = migration.legacyFile ?: return@mapNotNull null
                migration.legacyPreferences(appContext)?.let { name to it }
            }.toMap()
    }
}

/** The separate legacy preferences file of this migration, or null when it reads the main preferences. */
internal fun ScopedSettingsMigration.legacyPreferences(context: Context): SharedPreferences? =
    legacyFile?.let { file -> context.getSharedPreferences(file, Context.MODE_PRIVATE) }

/**
 * Removes chat [groupIdHex]'s keys under account [label] from [migration]'s separate legacy file, under the store's
 * lock so a concurrent import cannot read them halfway. Migrations reading the main preferences have nothing to do.
 */
internal suspend fun ScopedSettingsStore.removeLegacyChat(
    migration: ScopedSettingsMigration,
    context: Context,
    label: String,
    groupIdHex: String,
): Result<Unit> {
    val legacy = migration.legacyPreferences(context) ?: return Result.success(Unit)
    return edit { _, _ ->
        val keys = migration.chatKeys(label, groupIdHex)
        if (keys.none(legacy::contains)) return@edit null
        legacy.removeCommitted(keys)
        ScopedSettingsEdit()
    }
}

/** Retires [keys] durably, restoring the memory copy on failure so a retry still sees them. */
internal fun SharedPreferences.removeCommitted(keys: Collection<String>) {
    val present = all.filterKeys { it in keys }
    if (present.isEmpty()) return
    val editor = edit()
    present.keys.forEach(editor::remove)
    val saved = runCatching { editor.commit() }.getOrDefault(false)
    if (!saved) runCatching { restoreScopedPreferenceValues(present) }
    check(saved) { "legacy settings cleanup not saved" }
}
