package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.launch

/** Legacy preference families each registered scoped setting imports once, keyed by setting ID. */
private val SCOPED_SETTINGS_MIGRATIONS: Map<String, ScopedSettingsMigration> =
    SCOPED_SETTINGS.mapNotNull { spec -> spec.migration?.let { spec.key.id to it } }.toMap()

/** The scoped settings owner of loaded account [accountRef], or null before the account list holds it. */
internal fun WhiteNoiseAppState.settingOwner(accountRef: String? = activeAccountRef): SettingOwner? =
    accountRef?.let { label -> accounts.firstOrNull { it.label == label } }?.let(::settingOwnerOf)

/** The scoped settings owners of every loaded account. */
private fun WhiteNoiseAppState.owners(): List<SettingOwner> = accounts.mapNotNull(::settingOwnerOf)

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
    val store = scopedSettings
    val migration = SCOPED_SETTINGS_MIGRATIONS[key.id]
    return resolveSetting(key, at) { scope ->
        store.explicit(key, scope) ?: migration?.let { legacyValue(it, key, scope, store.legacy) }
    }
}

private fun <T : Any> WhiteNoiseAppState.legacyValue(
    migration: ScopedSettingsMigration,
    key: SettingKey<T>,
    scope: SettingScope,
    raw: Map<String, *>,
): T? {
    val importedAt = if (scope is SettingScope.Chat) scope.parent else scope
    if (scope is SettingScope.Account || scopedSettings.migrated(migration, importedAt)) return null
    val import =
        when (scope) {
            is SettingScope.Chat -> migration.owner(raw, scope.owner, accounts.mapNotNull(::settingOwnerOf))
            else -> migration.device(raw)
        }
    return import.values[ScopedPreferenceKey.encode(scope, key.id)]?.let(key.codec::decode)
}

/** Imports every pending legacy setting family for the device and [owners]. */
internal suspend fun WhiteNoiseAppState.migrateScopedSettings(owners: List<SettingOwner> = owners()): Result<Unit> =
    SCOPED_SETTINGS_MIGRATIONS.values
        .map { scopedSettings.migrate(it, owners) }
        .firstOrNull { it.isFailure } ?: Result.success(Unit)

/** Imports legacy setting values for the device and each account of a still-current accepted account list. */
internal fun WhiteNoiseAppState.scheduleScopedSettingsMigration(
    accounts: List<AccountSummaryFfi>,
    accountListToken: Long,
) {
    mutationsScope.launch {
        if (!accountListLifetime.isCurrent(accountListToken)) return@launch
        migrateScopedSettings(accounts.mapNotNull(::settingOwnerOf))
    }
}

/**
 * Stores [value] for [key] at [at], or clears it to inherit again when null. Pending legacy imports run first, so a
 * later import can never restore a value this write cleared. A value for an account that has since left the account
 * list is dropped, since that account's cleanup may already have run.
 */
internal suspend fun <T : Any> WhiteNoiseAppState.saveSetting(
    key: SettingKey<T>,
    at: SettingScope,
    value: T?,
): Result<Unit> {
    val imported = migrateScopedSettings()
    return when {
        imported.isFailure -> imported
        value == null -> scopedSettings.clear(key, at)
        else -> scopedSettings.set(key, at, value) { owner -> accounts.any { settingOwnerOf(it) == owner } }
    }
}

/**
 * Removes every setting of chat [groupIdHex] under account [label] and retires its legacy keys in the same commit, so
 * a later import cannot bring the deleted chat's value back. Pending imports run first, so another account that read
 * the same legacy key keeps its choice; if that import fails, its copy of this chat's choice is dropped with the key.
 */
internal suspend fun WhiteNoiseAppState.removeChatSettings(
    label: String,
    groupIdHex: String,
): Result<Unit> {
    migrateScopedSettings()
    val legacy = SCOPED_SETTINGS_MIGRATIONS.values.flatMapTo(mutableSetOf()) { it.chatKeys(label, groupIdHex) }
    return scopedSettings.removeChat(label, groupIdHex, legacy)
}

/** Saves like [saveSetting] without blocking the caller; a failed save keeps the old value and says so. */
internal fun <T : Any> WhiteNoiseAppState.updateSetting(
    key: SettingKey<T>,
    at: SettingScope,
    value: T?,
) {
    val attempt = beginHostPerformance(HostPerformanceOperationFfi.SETTINGS_SAVE)
    mutationsScope.launch {
        var result: Result<Unit>? = null
        try {
            result = saveSetting(key, at, value)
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
