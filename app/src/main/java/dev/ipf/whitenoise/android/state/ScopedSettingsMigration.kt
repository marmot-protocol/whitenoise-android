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
): Boolean = view.migrated(migration, scope)

/**
 * Imports [migration] for the device and then for each of [owners], each in one commit with its completion marker.
 * An existing canonical value wins over the legacy one, and a marked scope never imports again, so a cleared choice
 * cannot come back from legacy data an older version wrote. One scope's failure leaves it for the next attempt.
 *
 * Each commit checks [ownerLive] once under the commit lock and writes nothing for an owner it rejects, so an account
 * removed while the import waits between scopes gets neither its marker nor its values back.
 */
internal suspend fun ScopedSettingsStore.migrate(
    migration: ScopedSettingsMigration,
    owners: List<SettingOwner>,
    ownerLive: (SettingOwner) -> Boolean = { true },
): Result<Unit> {
    val scopes =
        listOf<SettingScope>(SettingScope.Device) +
            owners.mapNotNull { ScopedPreferenceKey.normalizedOwner(it)?.let(SettingScope::Account) }.distinct()
    var failure: Throwable? = null
    scopes.forEach { scope ->
        if (!migrated(migration, scope)) {
            migrateScope(migration, scope, owners, ownerLive).onFailure { failure = failure ?: it }
        }
    }
    return failure?.let { Result.failure(it) } ?: Result.success(Unit)
}

/**
 * Imports [scope] in one commit with its marker, unless it is already marked or its owner is no longer live. Liveness
 * is read once, after decoding, so one decision gates the values, the marker and the retired legacy keys together.
 */
private suspend fun ScopedSettingsStore.migrateScope(
    migration: ScopedSettingsMigration,
    scope: SettingScope,
    owners: List<SettingOwner>,
    ownerLive: (SettingOwner) -> Boolean,
): Result<Unit> {
    val marker = ScopedPreferenceKey.encode(scope, migration.markerId) ?: return Result.success(Unit)
    return edit { snapshot, raw ->
        if (marker in snapshot) return@edit null
        val import =
            when (scope) {
                is SettingScope.Account -> migration.owner(raw, scope.owner, owners)
                else -> migration.device(raw)
            }
        val live = liveOwners(owners, scope, ownerLive)
        if (scope.owner?.let { it in live } == false) return@edit null
        ScopedSettingsEdit(
            puts =
                import.values.filterKeys { it !in snapshot && importable(it, snapshot, migration, live) } +
                    (marker to MIGRATION_MARKER_VALUE),
            removes = import.retire,
        )
    }
}

/** The normalized owners among [owners] and [scope]'s owner that [ownerLive] accepts, read once per commit. */
private fun liveOwners(
    owners: List<SettingOwner>,
    scope: SettingScope,
    ownerLive: (SettingOwner) -> Boolean,
): Set<SettingOwner> =
    (owners + listOfNotNull(scope.owner))
        .mapNotNull { ScopedPreferenceKey.normalizedOwner(it) }
        .toSet()
        .filterTo(mutableSetOf(), ownerLive)

/**
 * Whether an imported value at [stored] may be written. A shared legacy key also imports for every other account that
 * read it; that copy is skipped for an account outside [live] or one that already completed its own import, whose
 * cleared choices legacy data must never restore.
 */
private fun importable(
    stored: String,
    snapshot: Map<String, String>,
    migration: ScopedSettingsMigration,
    live: Set<SettingOwner>,
): Boolean {
    val owner = ScopedPreferenceKey.parse(stored)?.owner ?: return true
    val marker = ScopedPreferenceKey.encode(SettingScope.Account(owner), migration.markerId)
    return owner in live && marker?.let { it in snapshot } != true
}
