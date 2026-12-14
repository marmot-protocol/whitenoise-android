package dev.ipf.whitenoise.android.state

/** Canonical `ss1:` values to import and the legacy keys they replace, retired in the same commit. */
internal data class LegacyImport(
    val values: Map<String, String> = emptyMap(),
    val retire: Set<String> = emptySet(),
)

/**
 * One setting family's one-way import of its legacy preference values. [device] and [owner] decode the raw
 * preferences with the family's historical rules; [owner] receives every known owner so a legacy record that several
 * owners read can be imported for each of them.
 */
internal class ScopedSettingsMigration(
    /** Stable setting ID of the completion marker stored at the device and at each account. */
    val markerId: String,
    val device: (raw: Map<String, *>) -> LegacyImport,
    val owner: (raw: Map<String, *>, owner: SettingOwner, owners: List<SettingOwner>) -> LegacyImport,
    /** Legacy keys that held chat [groupIdHex]'s choice under account [label], retired when the chat is deleted. */
    val chatKeys: (label: String, groupIdHex: String) -> Set<String> = { _, _ -> emptySet() },
)

private const val MIGRATION_MARKER_VALUE = "1"

/** Whether [migration] already completed at [scope], which is the device or an account. */
internal fun ScopedSettingsStore.migrated(
    migration: ScopedSettingsMigration,
    scope: SettingScope,
): Boolean = ScopedPreferenceKey.encode(scope, migration.markerId)?.let { it in snapshot } == true

/**
 * Imports [migration] for the device and then for each of [owners], each in one commit with its completion marker.
 * An existing canonical value wins over the legacy one, and a marked scope never imports again, so a cleared choice
 * cannot come back from legacy data an older version wrote. One scope's failure leaves it for the next attempt.
 */
internal suspend fun ScopedSettingsStore.migrate(
    migration: ScopedSettingsMigration,
    owners: List<SettingOwner>,
): Result<Unit> {
    val scopes =
        listOf<SettingScope>(SettingScope.Device) +
            owners.mapNotNull { ScopedPreferenceKey.normalizedOwner(it)?.let(SettingScope::Account) }.distinct()
    var failure: Throwable? = null
    scopes.forEach { scope ->
        if (!migrated(migration, scope)) {
            migrateScope(migration, scope, owners).onFailure { failure = failure ?: it }
        }
    }
    return failure?.let { Result.failure(it) } ?: Result.success(Unit)
}

private suspend fun ScopedSettingsStore.migrateScope(
    migration: ScopedSettingsMigration,
    scope: SettingScope,
    owners: List<SettingOwner>,
): Result<Unit> {
    val marker = ScopedPreferenceKey.encode(scope, migration.markerId) ?: return Result.success(Unit)
    return edit { snapshot, raw ->
        if (marker in snapshot) return@edit null
        val import =
            when (scope) {
                is SettingScope.Account -> migration.owner(raw, scope.owner, owners)
                else -> migration.device(raw)
            }
        ScopedSettingsEdit(
            puts = import.values.filterKeys { it !in snapshot } + (marker to MIGRATION_MARKER_VALUE),
            removes = import.retire,
        )
    }
}
