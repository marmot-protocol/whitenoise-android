package dev.ipf.whitenoise.android.state

import java.util.concurrent.ConcurrentHashMap

/** A memoized owner import: the setting family, the owner and the account list it was decoded for. */
private typealias OwnerImportKey = Triple<ScopedSettingsMigration, SettingOwner, List<SettingOwner>>

/**
 * One commit's published state: the [scoped] `ss1:` values and the other main preferences in [legacy]. A resolution
 * reads both from one view, so a commit that imports a value and retires its legacy key lands for it all at once.
 */
internal class ScopedSettingsView(
    val scoped: Map<String, String>,
    val legacy: Map<String, *>,
) {
    private val ownerImports = ConcurrentHashMap<OwnerImportKey, LegacyImport>()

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

    /**
     * [migration]'s pending import for [owner] from [legacy], decoded once per view and account list, so the legacy
     * fallback of every transcript bubble before the import commits does not rescan the preferences.
     */
    fun ownerImport(
        migration: ScopedSettingsMigration,
        owner: SettingOwner,
        owners: List<SettingOwner>,
    ): LegacyImport = ownerImports.getOrPut(Triple(migration, owner, owners)) { migration.owner(legacy, owner, owners) }
}
