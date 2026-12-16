package dev.ipf.whitenoise.android.state

/** Canonical `ss1:` values to import and the legacy keys they replace, retired in the same commit. */
internal data class LegacyImport(
    val values: Map<String, String> = emptyMap(),
    val retire: Set<String> = emptySet(),
)

/** A published owner list and a check that it still applies after decoding that scope's legacy keys. */
internal class ScopedSettingsOwners(
    val owners: List<SettingOwner>,
    val isCurrent: () -> Boolean = { true },
)

internal class ScopedSettingsOwnersChanged : IllegalStateException("Account list changed during scoped settings import")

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
    /** The historical account label in a main preference key, or null for keys outside this import. */
    val legacyAccountLabel: (String) -> String? = { null },
    /** Levels that can receive an imported value. Clearing any other level needs no legacy commit. */
    val legacyLevels: Set<SettingLevel> = SettingLevel.entries.toSet(),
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
 * Each commit reads one [currentOwners] snapshot under the lock. A removed account gets neither its marker nor
 * its values back, and accounts that share a legacy key are checked against the same snapshot. [requireCurrent]
 * reports an interrupted import as a failure to callers that need it to finish before changing settings.
 */
internal suspend fun ScopedSettingsStore.migrate(
    migration: ScopedSettingsMigration,
    owners: List<SettingOwner>,
    requireCurrent: Boolean = false,
    currentOwners: () -> ScopedSettingsOwners = { ScopedSettingsOwners(owners) },
): Result<Unit> {
    val scopes =
        listOf<SettingScope>(SettingScope.Device) +
            owners.mapNotNull { ScopedPreferenceKey.normalizedOwner(it)?.let(SettingScope::Account) }.distinct()
    var failure: Throwable? = null
    scopes.forEach { scope ->
        migrateScope(migration, scope, requireCurrent, currentOwners).onFailure { failure = failure ?: it }
    }
    return failure?.let { Result.failure(it) } ?: Result.success(Unit)
}

/** Imports [scope] using the same owners for decoding and filtering. A stale decode retires no legacy keys. */
internal suspend fun ScopedSettingsStore.migrateScope(
    migration: ScopedSettingsMigration,
    scope: SettingScope,
    requireCurrent: Boolean,
    currentOwners: () -> ScopedSettingsOwners,
): Result<Unit> {
    val marker = ScopedPreferenceKey.encode(scope, migration.markerId)
    if (marker == null || migrated(migration, scope)) return Result.success(Unit)
    return edit { snapshot, raw ->
        if (marker in snapshot) return@edit null
        val current = currentOwners()
        val live = current.owners.mapNotNullTo(mutableSetOf(), ScopedPreferenceKey::normalizedOwner)
        if (scope.owner?.let { it in live } == false) return@edit null
        val import =
            when (scope) {
                is SettingScope.Account -> migration.owner(raw, scope.owner, current.owners)
                else -> migration.device(raw)
            }
        if (!current.isCurrent()) {
            if (requireCurrent) throw ScopedSettingsOwnersChanged()
            return@edit null
        }
        ScopedSettingsEdit(
            puts =
                import.values.filterKeys { it !in snapshot && importable(it, snapshot, migration, live) } +
                    (marker to MIGRATION_MARKER_VALUE),
            removes = import.retire,
        )
    }
}

/** Settles this family's legacy choice before clearing it, retrying once after a new list is published. */
internal suspend fun WhiteNoiseAppState.migrateLegacyBeforeClear(
    key: SettingKey<*>,
    at: SettingScope,
): Result<Unit> {
    val migration = SCOPED_SETTINGS_MIGRATIONS[key.id]
    if (migration == null || at.level !in migration.legacyLevels) return Result.success(Unit)
    val scope = if (at is SettingScope.Chat) at.parent else at
    val imported = migrateScopeForClear(migration, scope)
    return if (imported.exceptionOrNull() is ScopedSettingsOwnersChanged) {
        migrateScopeForClear(migration, scope)
    } else {
        imported
    }
}

private suspend fun WhiteNoiseAppState.migrateScopeForClear(
    migration: ScopedSettingsMigration,
    scope: SettingScope,
): Result<Unit> =
    scopedSettings.migrateScope(migration, scope, requireCurrent = true) {
        if (scope == SettingScope.Device) {
            ScopedSettingsOwners(emptyList())
        } else {
            // A refresh can start without changing the owner list visible to this action.
            val published = accounts
            ScopedSettingsOwners(scopedSettingOwners(published)) { accounts === published }
        }
    }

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

/** Retires an account's raw legacy choices, copying any values still shared by an unimported account. */
internal fun ScopedSettingsMigration.accountRemovalEdit(
    snapshot: Map<String, String>,
    raw: Map<String, *>,
    match: AccountResidueMatch,
    survivors: List<SettingOwner>,
): ScopedSettingsEdit {
    val removed = raw.filterKeys { legacyAccountLabel(it)?.let(match::trimmedLabel) == true }
    if (removed.isEmpty() || survivors.isEmpty()) return ScopedSettingsEdit(removes = removed.keys)

    val labels = removed.keys.mapNotNullTo(mutableSetOf(), legacyAccountLabel)
    val live = survivors.toSet()
    val values =
        survivors
            .filter { it.label.trim() in labels }
            .flatMap { owner(raw, it, survivors).values.entries }
            .filter { (key) -> key !in snapshot && importable(key, snapshot, this, live) }
            .associate { it.toPair() }
    return ScopedSettingsEdit(puts = values, removes = removed.keys)
}
