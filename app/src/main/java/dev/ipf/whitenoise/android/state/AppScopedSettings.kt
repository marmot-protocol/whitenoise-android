package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Creates the settings store with the legacy files it must publish alongside canonical values. */
internal fun createScopedSettingsStore(
    preferences: SharedPreferences,
    commitMutex: Mutex,
    context: Context,
): ScopedSettingsStore {
    val legacyFiles =
        SCOPED_SETTINGS_MIGRATIONS.values
            .distinct()
            .mapNotNull { migration ->
                val name = migration.legacyFile ?: return@mapNotNull null
                migration.legacyPreferences(context)?.let { name to it }
            }.toMap()
    return ScopedSettingsStore(preferences, commitMutex, legacyFiles = legacyFiles)
}

/** The scoped settings owner of loaded account [accountRef], or null before the account list holds it. */
internal fun WhiteNoiseAppState.settingOwner(accountRef: String? = activeAccountRef): SettingOwner? =
    accountRef?.let { label -> accounts.firstOrNull { it.label == label } }?.let(::settingOwnerOf)

/** Normalizes one account list in stable order so memoized imports key on the set. */
internal fun WhiteNoiseAppState.scopedSettingOwners(published: List<AccountSummaryFfi> = accounts): List<SettingOwner> =
    published.mapNotNull(::settingOwnerOf).distinct().sortedWith(compareBy({ it.label }, { it.accountIdHex }))

/** Whether [owner] is still a loaded account; Sign Out & Wipe and list retention drop it before their cleanup. */
private fun WhiteNoiseAppState.ownerLive(owner: SettingOwner): Boolean = accounts.any { settingOwnerOf(it) == owner }

/** [account]'s scoped settings owner with a normalized account ID, or null when its label or ID is unusable. */
private fun settingOwnerOf(account: AccountSummaryFfi): SettingOwner? {
    val owner = SettingOwner(account.label, account.accountIdHex)
    return ScopedPreferenceKey.normalizedOwner(owner)
}

/**
 * The effective value of [key] at [at]. Until a scope's legacy import commits, its legacy value still applies, so
 * the first frames after an upgrade match what the previous version showed.
 */
internal fun <T : Any> WhiteNoiseAppState.resolveSetting(
    key: SettingKey<T>,
    at: SettingScope,
): ResolvedSetting<T> {
    val view = scopedSettings.view
    val migration = SCOPED_SETTINGS_MIGRATIONS[key.id]
    return resolveSetting(key, at) { scope ->
        view.explicit(key, scope) ?: migration?.let { legacyValue(it, key, scope, view) }
    }
}

/**
 * The legacy value of [key] at [scope] while [migration] has not yet imported it, read from the same [view].
 */
private fun <T : Any> WhiteNoiseAppState.legacyValue(
    migration: ScopedSettingsMigration,
    key: SettingKey<T>,
    scope: SettingScope,
    view: ScopedSettingsView,
): T? {
    val importedAt = if (scope is SettingScope.Chat) scope.parent else scope
    if (scope is SettingScope.Account || view.migrated(migration, importedAt)) return null
    val import =
        when (scope) {
            is SettingScope.Chat -> view.ownerImport(migration, scope.owner, scopedSettingOwners())
            else -> migration.device(view.legacyFor(migration))
        }
    return import.values[ScopedPreferenceKey.encode(scope, key.id)]?.let(key.codec::decode)
}

/**
 * Imports pending legacy settings for the device and [owners]. Each commit uses one published list for the
 * decoder and the live-owner filter, and abandons the edit if that list changes during decoding.
 */
internal suspend fun WhiteNoiseAppState.migrateScopedSettings(
    owners: List<SettingOwner> = scopedSettingOwners(),
    accountListToken: Long? = null,
): Result<Unit> {
    val imported =
        SCOPED_SETTINGS_MIGRATIONS.values.distinct().map { migration ->
            scopedSettings.migrate(
                migration,
                owners,
                migration.legacyPreferences(appContext),
                requireCurrent = accountListToken == null,
            ) {
                val token = accountListToken ?: accountListLifetime.capture()
                val published = accounts
                ScopedSettingsOwners(scopedSettingOwners(published)) {
                    accounts === published && accountListLifetime.isCurrent(token)
                }
            }
        }
    return imported.firstOrNull { it.isFailure } ?: Result.success(Unit)
}

/**
 * Imports legacy setting values for the device and each account of a still-current accepted account list. The list
 * token and the account are checked again in each account's commit, since the import suspends between scopes.
 */
internal fun WhiteNoiseAppState.scheduleScopedSettingsMigration(
    accounts: List<AccountSummaryFfi>,
    accountListToken: Long,
) {
    mutationsScope.launch {
        if (!accountListLifetime.isCurrent(accountListToken)) return@launch
        migrateScopedSettings(scopedSettingOwners(accounts), accountListToken)
    }
}

/**
 * Stores [value] for [key] at [at], or clears it to inherit again when null. A canonical value takes precedence over
 * a later import. Clearing first settles only the affected family's scope, so a later import cannot restore the
 * cleared choice. The store drops explicit writes for accounts that have left the list.
 */
internal suspend fun <T : Any> WhiteNoiseAppState.saveSetting(
    key: SettingKey<T>,
    at: SettingScope,
    value: T?,
): Result<Unit> {
    if (value != null) return scopedSettings.set(key, at, value, this::ownerLive)
    val imported = migrateLegacyBeforeClear(key, at)
    return if (imported.isFailure) imported else scopedSettings.clear(key, at)
}

/**
 * Removes every setting of chat [groupIdHex] under account [label] and retires its legacy keys in the same commit, so
 * a later import cannot bring the deleted chat's value back. Pending imports run first, so another account that read
 * the same legacy key keeps its choice. The local delete journal can retry if an import or the removal fails.
 * Earlier saves finish before cleanup takes the lock, so a queued save cannot recreate the removed choice.
 * Keys in a separate legacy file go first, so a failure there leaves the chat for the cleanup journal to retry.
 */
internal suspend fun WhiteNoiseAppState.removeChatSettings(
    label: String,
    groupIdHex: String,
): Result<Unit> =
    scopedSettings.saveOrder.withLock {
        val imported = migrateScopedSettings()
        if (imported.isFailure) return@withLock imported
        val migrations = SCOPED_SETTINGS_MIGRATIONS.values.distinct()
        val separate = migrations.map { scopedSettings.removeLegacyChat(it, appContext, label, groupIdHex) }
        val shared = migrations.filter { it.legacyFile == null }
        val legacy = shared.flatMapTo(mutableSetOf()) { it.chatKeys(label, groupIdHex) }
        separate.firstOrNull { it.isFailure } ?: scopedSettings.removeChat(label, groupIdHex, legacy)
    }

/**
 * Saves like [saveSetting] without blocking the caller; a failed save keeps the old value and says so. Saves commit in
 * the order they were requested, so the last of several quick edits is the one that stays.
 */
internal fun <T : Any> WhiteNoiseAppState.updateSetting(
    key: SettingKey<T>,
    at: SettingScope,
    value: T?,
) {
    val attempt = beginHostPerformance(HostPerformanceOperationFfi.SETTINGS_SAVE)
    mutationsScope.launch {
        var result: Result<Unit>? = null
        try {
            result = scopedSettings.saveOrder.withLock { saveSetting(key, at, value) }
        } finally {
            when {
                result == null -> attempt.cancel()
                result.isSuccess -> attempt.success()
                else -> attempt.failure()
            }
        }
        if (result?.isFailure == true) {
            presentTransient(R.string.scoped_setting_save_failed, kind = TransientNoticeKind.Information)
        }
    }
}
