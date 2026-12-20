package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** Reading unread messages aloud on open in the shared scoped-settings UI: On/Off at the device, account and chat. */
internal val TTS_AUTO_READ =
    ScopedSettingSpec(
        key = TTS_AUTO_READ_SETTING,
        title = R.string.tts_auto_read_title,
        icon = R.drawable.ic_record_voice_over,
        options = ON_OFF_OPTIONS,
        description = R.string.tts_auto_read_default_global_subtitle,
        explanation = R.string.explanation_appearance_tts_auto_read,
        aliases = R.string.settings_search_alias_tts_auto_read,
        migration = TtsAutoReadPreferences.migration,
    )

/** The device default for reading unread messages aloud, and whether it was chosen. */
internal fun WhiteNoiseAppState.ttsAutoReadForDevice() = settingForDevice(TTS_AUTO_READ_SETTING)

/** Saves the device default that accounts and chats without their own choice follow. */
internal fun WhiteNoiseAppState.updateTtsAutoReadDeviceDefault(enabled: Boolean) {
    updateSetting(TTS_AUTO_READ_SETTING, SettingScope.Device, enabled)
}

/**
 * Whether chat [groupIdHex] of [accountRef] reads its unread messages aloud on open. Nothing is read before that
 * account loads, since the chat's own Off may not be known yet.
 */
internal fun WhiteNoiseAppState.ttsAutoReadInGroup(
    groupIdHex: String,
    accountRef: String?,
): Boolean {
    val owner = settingOwner(accountRef) ?: return false
    return resolveSetting(TTS_AUTO_READ_SETTING, SettingScope.Chat(owner, groupIdHex)).value
}

/** Stores the opposite of [on] as chat [groupIdHex]'s own choice, as the header shortcut does. */
internal fun WhiteNoiseAppState.toggleTtsAutoReadInChat(
    groupIdHex: String,
    on: Boolean,
    accountRef: String?,
) {
    updateSettingInChat(TTS_AUTO_READ_SETTING, groupIdHex, !on, accountRef)
}

/** Commits surviving accounts' choices before a wipe retires their shared legacy chat records. */
internal suspend fun WhiteNoiseAppState.removeWipedLegacyAutoRead(match: AccountResidueMatch) {
    val migration = TtsAutoReadPreferences.migration
    val survivors = { legacyAutoReadSurvivors(match) }
    val pendingOwners = survivors().owners
    if (pendingOwners.isNotEmpty()) {
        scopedSettings
            .migrate(
                migration,
                pendingOwners,
                migration.legacyPreferences(appContext),
                requireCurrent = true,
                currentOwners = survivors,
            ).getOrThrow()
    }
    scopedSettings
        .edit { snapshot, _ ->
            val current = survivors()
            val saved =
                current.owners.all { owner ->
                    val marker = ScopedPreferenceKey.encode(SettingScope.Account(owner), migration.markerId)
                    marker != null && marker in snapshot
                }
            check(saved && current.isCurrent()) { "legacy auto-read choices still needed" }
            ttsAutoReadPreferences.removeAccounts(match::trimmedLabel)
            null
        }.getOrThrow()
}

/** The accepted account list can still contain the departing account when its preferences are wiped. */
private fun WhiteNoiseAppState.legacyAutoReadSurvivors(match: AccountResidueMatch): ScopedSettingsOwners {
    val token = accountListLifetime.capture()
    val published = accounts
    val owners =
        published.mapNotNull { account ->
            if (match.label(account.label) || !match.trimmedLabel(account.label.trim())) return@mapNotNull null
            ScopedPreferenceKey.normalizedOwner(SettingOwner(account.label, account.accountIdHex))
        }
    return ScopedSettingsOwners(owners) {
        accounts === published && accountListLifetime.isCurrent(token)
    }
}

/**
 * After a committed auto-read change, from any screen or import, revokes pending auto-read and stops owned
 * auto-read speech in a chat that no longer reads aloud. Changes that cancel out before the watcher runs are not
 * seen. The watcher shares the state dispatcher and exception handling. It stays outside finite mutations and stops
 * when the state cancels its mutation scope.
 */
internal fun WhiteNoiseAppState.watchTtsAutoReadChanges(): Job {
    val suffix = ":${TTS_AUTO_READ_SETTING.id}"
    val scope = CoroutineScope(mutationsScope.coroutineContext + SupervisorJob())
    val watcher =
        scope.launch {
            scopedSettings.values
                .map { values -> values.filterKeys { it.endsWith(suffix) } }
                .distinctUntilChanged()
                .drop(1)
                .collect { readAloud.onTtsAutoReadChanged() }
        }
    mutationsScope.coroutineContext.job.invokeOnCompletion { watcher.cancel() }
    return watcher
}
