package dev.ipf.whitenoise.android.translation

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ON_OFF_OPTIONS
import dev.ipf.whitenoise.android.state.ScopedSettingEditRequest
import dev.ipf.whitenoise.android.state.ScopedSettingEditor
import dev.ipf.whitenoise.android.state.ScopedSettingSpec
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseChoicePage
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePageChoice
import dev.ipf.whitenoise.android.ui.settings.ScopedSourceIcon
import dev.ipf.whitenoise.android.ui.settings.settingSourceDescription

/**
 * Automatic incoming translation in the shared scoped-settings UI. Its picker carries the provider disclosure, since
 * every control that can turn translation on shows it.
 */
internal val TRANSLATION_ENABLED =
    ScopedSettingSpec(
        key = TRANSLATION_ENABLED_SETTING,
        title = R.string.translation_automatic,
        icon = R.drawable.ic_translate,
        options = ON_OFF_OPTIONS,
        description = R.string.translation_privacy_warning,
        migration = TranslationLegacyImport.migration,
        describeBeforeChoices = true,
    )

/** The language automatic translation writes into, chosen from the reviewed catalog with [TranslationTargetEditor]. */
internal val TRANSLATION_TARGET =
    ScopedSettingSpec(
        key = TRANSLATION_TARGET_SETTING,
        title = R.string.translation_target_language,
        icon = R.drawable.ic_language,
        editor = TranslationTargetEditor,
        aliases = R.string.settings_search_alias_translation_target,
        migration = TranslationLegacyImport.migration,
    )

/**
 * The searchable language page for one account or chat: Default pinned above the search, naming the inherited
 * language beside its source icon and selected while the level has no language of its own, then each catalog target
 * with its flag. A saved code outside the catalog selects no row and reads as "Choose a language", so it is replaced
 * rather than kept silently.
 */
internal object TranslationTargetEditor : ScopedSettingEditor<String> {
    @Composable
    override fun label(value: String): String {
        val choices = rememberTranslationLanguageChoices(allowDetection = false)
        return choices.targetLabel(value)
    }

    @Suppress("FunctionNaming")
    @Composable
    override fun Editor(request: ScopedSettingEditRequest<String>) {
        val choices = rememberTranslationLanguageChoices(allowDetection = false)
        val languages =
            choices.codes.map { code ->
                WhiteNoisePageChoice<String?>(
                    value = code,
                    title = choices.label(code),
                    leading = { TranslationLanguageCue(translationLanguageFlag(code)) },
                )
            }
        WhiteNoiseChoicePage(
            title = stringResource(R.string.translation_target_language),
            choices = languages,
            pinned = defaultChoice(request, choices),
            selected = request.explicit,
            onSelect = request.onSelect,
            onDismiss = request.onDismiss,
            searchPlaceholder = stringResource(R.string.translation_search_languages),
            matches = { choice, query ->
                choice.value?.let { filterLanguageCodes(listOf(it), choices.label, query).isNotEmpty() } == true
            },
            rowTag = { _, code -> "translation.language.${code ?: DEFAULT_ROW}" },
            searchTag = "translation.language.search",
            emptyText = stringResource(R.string.no_matches),
        )
    }

    /** Names the inherited language and speaks its source once. */
    @Composable
    private fun defaultChoice(
        request: ScopedSettingEditRequest<String>,
        choices: TranslationLanguageChoices,
    ): WhiteNoisePageChoice<String?> {
        val parent = request.parent
        val title = stringResource(R.string.setting_default_value, choices.targetLabel(parent.value))
        val spoken = title + ", " + stringResource(settingSourceDescription(parent.source))
        val muted = MaterialTheme.colorScheme.onSurfaceVariant
        return WhiteNoisePageChoice(
            value = null,
            title = title,
            accessibilityLabel = spoken,
            // An empty cue slot keeps the label in line with the language names; the source icon trails it, as
            // in every other Default row.
            leading = { TranslationCueSlot {} },
            trailing = { ScopedSourceIcon(parent.source, muted, Modifier.clearAndSetSemantics {}) },
        )
    }

    /**
     * The catalog name of target [code], or "Choose a language" for a code automatic translation cannot write into,
     * such as a source-only language, so the row never names a language that is paused.
     */
    @Composable
    private fun TranslationLanguageChoices.targetLabel(code: String): String =
        if (code in codes) label(code) else stringResource(R.string.translation_choose_language)

    private const val DEFAULT_ROW = "default"
}
