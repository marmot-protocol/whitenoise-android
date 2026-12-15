package dev.ipf.whitenoise.android.translation

import dev.ipf.whitenoise.android.state.ResolvedSetting
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.resolveSetting
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.state.updateSetting

/** Automatic incoming translation at one scope: the switch and the target language, each with its source. */
internal data class TranslationSettings(
    val enabled: ResolvedSetting<Boolean>,
    val target: ResolvedSetting<String>,
) {
    /** The choice automatic translation uses; a target outside the catalog pauses it instead of substituting. */
    val choice: TranslationChoice
        get() = TranslationChoice(enabled.value, usableTarget(target.value))
}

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
internal fun WhiteNoiseAppState.translationSettings(scope: SettingScope = SettingScope.Device): TranslationSettings {
    val enabled = resolveSetting(TRANSLATION_ENABLED_SETTING, scope)
    return TranslationSettings(enabled, resolveSetting(TRANSLATION_TARGET_SETTING, scope))
}

/**
 * The choice automatic translation uses for chat [groupIdHex] of [accountRef]. Off until that account loads, so a
 * conversation never translates on a value it cannot attribute to its account.
 */
internal fun WhiteNoiseAppState.translationChoiceForChat(
    accountRef: String?,
    groupIdHex: String,
): TranslationChoice {
    val scope = translationScope(accountRef, groupIdHex)
    return scope?.let { translationSettings(it).choice } ?: TranslationChoice(enabled = false, target = null)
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
