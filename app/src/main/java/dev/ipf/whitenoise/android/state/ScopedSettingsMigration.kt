package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences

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
    /**
     * The separate preferences file that holds the legacy values, or null when they live in the main preferences.
     * A separate file cannot commit with the import, so its keys are retired only after the import commits.
     */
    val legacyFile: String? = null,
)

/** The separate legacy preferences file of this migration, or null when it reads the main preferences. */
internal fun ScopedSettingsMigration.legacyPreferences(context: Context): SharedPreferences? =
    legacyFile?.let { file -> context.getSharedPreferences(file, Context.MODE_PRIVATE) }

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
 *
 * With a separate [legacy] file, a marked scope's imported keys are removed from it after the import commits, and
 * again on every later run, so an interrupted cleanup finishes on the next load.
 */
internal suspend fun ScopedSettingsStore.migrate(
    migration: ScopedSettingsMigration,
    owners: List<SettingOwner>,
    legacy: SharedPreferences? = null,
    requireCurrent: Boolean = false,
    currentOwners: () -> ScopedSettingsOwners = { ScopedSettingsOwners(owners) },
): Result<Unit> {
    val scopes =
        listOf<SettingScope>(SettingScope.Device) +
            owners.mapNotNull { ScopedPreferenceKey.normalizedOwner(it)?.let(SettingScope::Account) }.distinct()
    var failure: Throwable? = null
    scopes.forEach { scope ->
        val result = migrateScope(migration, scope, legacy, requireCurrent, currentOwners)
        val retired =
            if (legacy != null && result.isSuccess) {
                retireLegacy(migration, scope, legacy, requireCurrent, currentOwners)
            } else {
                result
            }
        retired.onFailure { failure = failure ?: it }
    }
    return failure?.let { Result.failure(it) } ?: Result.success(Unit)
}

/** Imports [scope] using the same owners for decoding and filtering. A stale decode retires no legacy keys. */
internal suspend fun ScopedSettingsStore.migrateScope(
    migration: ScopedSettingsMigration,
    scope: SettingScope,
    legacy: SharedPreferences?,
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
        val import = migration.importAt(scope, legacy?.all ?: raw, current.owners)
        if (!current.isCurrent()) {
            if (requireCurrent) throw ScopedSettingsOwnersChanged()
            return@edit null
        }
        ScopedSettingsEdit(
            puts =
                import.values.filterKeys { it !in snapshot && importable(it, snapshot, migration, live) } +
                    (marker to MIGRATION_MARKER_VALUE),
            removes = if (legacy == null) import.retire else emptySet(),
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
    scopedSettings.migrateScope(migration, scope, migration.legacyPreferences(appContext), requireCurrent = true) {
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

/**
 * Removes the keys a committed import at [scope] replaced from the separate [legacy] file. It runs under the store's
 * lock, so it never races another import or a chat removal. If a surviving account still needs an imported value,
 * the separate keys remain for its import. Malformed keys the import skipped stay for recovery.
 */
private suspend fun ScopedSettingsStore.retireLegacy(
    migration: ScopedSettingsMigration,
    scope: SettingScope,
    legacy: SharedPreferences,
    requireCurrent: Boolean,
    currentOwners: () -> ScopedSettingsOwners,
): Result<Unit> {
    val marker = ScopedPreferenceKey.encode(scope, migration.markerId) ?: return Result.success(Unit)
    if (!migrated(migration, scope) || legacy.all.isEmpty()) return Result.success(Unit)
    return edit { snapshot, _ ->
        if (marker !in snapshot) return@edit null
        val current = currentOwners()
        val live = current.owners.mapNotNullTo(mutableSetOf(), ScopedPreferenceKey::normalizedOwner)
        if (scope.owner?.let { it in live } == false) return@edit null
        val import = migration.importAt(scope, legacy.all, current.owners)
        if (import.retire.isEmpty()) return@edit null
        if (import.values.keys.any { it !in snapshot && importable(it, snapshot, migration, live) }) return@edit null
        if (!current.isCurrent()) {
            if (requireCurrent) throw ScopedSettingsOwnersChanged()
            return@edit null
        }
        legacy.removeCommitted(import.retire)
        ScopedSettingsEdit()
    }
}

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

/** Decodes [raw] legacy values for the device or for one account. */
internal fun ScopedSettingsMigration.importAt(
    scope: SettingScope,
    raw: Map<String, *>,
    owners: List<SettingOwner>,
): LegacyImport =
    when (scope) {
        is SettingScope.Account -> owner(raw, scope.owner, owners)
        is SettingScope.Chat -> owner(raw, scope.owner, owners)
        SettingScope.Device -> device(raw)
    }
