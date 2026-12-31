package dev.ipf.whitenoise.android.translation

import dev.ipf.whitenoise.android.state.BooleanSettingCodec
import dev.ipf.whitenoise.android.state.ResolvedSetting
import dev.ipf.whitenoise.android.state.SettingCodec
import dev.ipf.whitenoise.android.state.SettingKey
import dev.ipf.whitenoise.android.state.SettingLevel
import dev.ipf.whitenoise.android.state.SettingSource

/**
 * Whether incoming messages are translated automatically. A chat inherits its account's value, which inherits the
 * device's; the factory default keeps translation off, so nothing leaves the device before someone opts in.
 */
internal val TRANSLATION_ENABLED_SETTING =
    SettingKey(
        id = "translation.enabled",
        codec = BooleanSettingCodec,
        default = { false },
        allowedScopes = setOf(SettingLevel.Device, SettingLevel.Account, SettingLevel.Chat),
    )

/**
 * The language incoming messages are translated into, inherited like [TRANSLATION_ENABLED_SETTING]. Until someone
 * chooses, it follows the device language at each read. A stored code outside the catalog stays as it is, so the
 * settings can offer recovery instead of quietly translating into another language.
 */
internal val TRANSLATION_TARGET_SETTING =
    SettingKey(
        id = "translation.target",
        codec = TranslationTargetCodec,
        default = { OfflineTranslatorLanguageCatalog.systemTarget() },
        allowedScopes = setOf(SettingLevel.Device, SettingLevel.Account, SettingLevel.Chat),
    )

/** Stores an engine target code exactly as written; whether the catalog still supports it is decided on use. */
internal object TranslationTargetCodec : SettingCodec<String> {
    override fun encode(value: String): String = value

    override fun decode(stored: String): String = stored
}

/** Use the provider's default only for an unset target. A saved target still belongs to the reader. */
internal fun ResolvedSetting<String>.forTranslationProvider(provider: TranslationProvider): ResolvedSetting<String> =
    if (source == SettingSource.Factory) copy(value = OfflineTranslatorLanguageCatalog.systemTarget(provider)) else this

/** Automatic incoming translation at one scope: the switch and the target language, each with its source. */
internal data class TranslationSettings(
    val enabled: ResolvedSetting<Boolean>,
    val target: ResolvedSetting<String>,
) {
    /** The choice automatic translation uses; a target outside the catalog pauses it instead of substituting. */
    val choice: TranslationChoice
        get() = TranslationChoice(enabled.value, usableTarget(target.value))
}
