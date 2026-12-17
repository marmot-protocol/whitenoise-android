package dev.ipf.whitenoise.android.state

import java.util.concurrent.ConcurrentHashMap

/** A memoized owner import: the setting family, the owner and the account list it was decoded for. */
private typealias OwnerImportKey = Triple<ScopedSettingsMigration, SettingOwner, List<SettingOwner>>

/**
 * The [scoped] `ss1:` values, other main preferences in [legacy], and snapshots of [legacyFiles]. A resolution
 * reads canonical and fallback data from one view even while the import retires data in a separate file.
 * [legacySnapshot] may defer reading those files, as long as it is read before any edit can change them.
 */
internal class ScopedSettingsView(
    val scoped: Map<String, String>,
    val legacy: Map<String, *>,
    legacySnapshot: Lazy<Map<String, Map<String, *>>> = lazyOf(emptyMap()),
) {
    /** Raw preferences of each separate legacy file by file name, as of this view. */
    val legacyFiles: Map<String, Map<String, *>> by legacySnapshot

    private val ownerImports = ConcurrentHashMap<OwnerImportKey, LegacyImport>()
    private val raw by lazy { legacy + scoped }

    /** The value stored exactly at [at] in this view, or null when absent, malformed or not allowed there. */
    fun <T : Any> explicit(
        key: SettingKey<T>,
        at: SettingScope,
    ): T? = explicitIn(scoped, key, at)

    /** Whether [migration] had completed at [scope], which is the device or an account, as of this view. */
    fun migrated(
        migration: ScopedSettingsMigration,
        scope: SettingScope,
    ): Boolean = ScopedPreferenceKey.encode(scope, migration.markerId)?.let { it in scoped } == true

    /** The raw preferences of [migration]'s legacy file as of this view. */
    fun legacyFor(migration: ScopedSettingsMigration): Map<String, *> {
        val file = migration.legacyFile ?: return legacy
        return legacyFiles[file].orEmpty()
    }

    /**
     * [migration]'s pending import for [owner] can inherit an already committed device setting. Decode it once per
     * view and account list so the legacy fallback does not rescan the preferences for every transcript bubble.
     */
    fun ownerImport(
        migration: ScopedSettingsMigration,
        owner: SettingOwner,
        owners: List<SettingOwner>,
    ): LegacyImport =
        ownerImports.getOrPut(Triple(migration, owner, owners)) {
            migration.owner(if (migration.legacyFile == null) raw else legacyFor(migration), owner, owners)
        }
}
