package dev.ipf.whitenoise.android.translation

import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.resolveSetting
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.state.updateSetting

/** Whether [target] is a reviewed engine target, or null when a saved code left the catalog and needs a new choice. */
internal fun usableTarget(target: String): String? = target.takeIf(OfflineTranslatorLanguageCatalog::supportsTarget)

/**
 * The account scope of loaded account [accountRef], or the scope of its chat [groupIdHex] when given. Null before
 * that account loads, so nothing is read or saved for an account the settings cannot attribute.
 */
internal fun WhiteNoiseAppState.translationScope(
    accountRef: String?,
    groupIdHex: String? = null,
): SettingScope? {
    val owner = settingOwner(accountRef) ?: return null
    return groupIdHex?.let { SettingScope.Chat(owner, it) } ?: SettingScope.Account(owner)
}

/** Automatic translation as it applies at [scope], following the chat, then the account, then the device. */
internal fun WhiteNoiseAppState.translationSettings(
    scope: SettingScope = SettingScope.Device,
    provider: TranslationProvider = TranslationPreferences(appContext).provider(),
): TranslationSettings {
    val enabled = resolveSetting(TRANSLATION_ENABLED_SETTING, scope)
    val target = resolveSetting(TRANSLATION_TARGET_SETTING, scope).forTranslationProvider(provider)
    return TranslationSettings(enabled, target)
}

/**
 * The choice automatic translation uses for chat [groupIdHex] of [accountRef]. Off until that account loads, so a
 * conversation never translates on a value it cannot attribute to its account.
 */
internal fun WhiteNoiseAppState.translationChoiceForChat(
    accountRef: String?,
    groupIdHex: String,
    provider: TranslationProvider = TranslationPreferences(appContext).provider(),
): TranslationChoice {
    val scope = translationScope(accountRef, groupIdHex) ?: return TranslationChoice(enabled = false, target = null)
    val choice = translationSettings(scope, provider).choice
    val target = choice.target ?: return choice
    // Suspend automatic translation but keep the target so a manual request can report why it is unavailable.
    return if (provider.showsLanguage(target)) {
        choice
    } else {
        choice.copy(target = null, unavailableProviderTarget = target)
    }
}

/**
 * Saves the automatic translation switch at [scope]; null follows the parent again. Callers show the provider
 * disclosure beside every control that can turn it on.
 */
internal fun WhiteNoiseAppState.updateTranslationEnabled(
    scope: SettingScope,
    enabled: Boolean?,
) {
    updateSetting(TRANSLATION_ENABLED_SETTING, scope, enabled)
}

/** Saves a reviewed target language at [scope]; null follows the parent again. Codes outside the catalog fail. */
internal fun WhiteNoiseAppState.updateTranslationTarget(
    scope: SettingScope,
    target: String?,
) {
    require(target == null || OfflineTranslatorLanguageCatalog.supportsTarget(target))
    updateSetting(TRANSLATION_TARGET_SETTING, scope, target)
}
