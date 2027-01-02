@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.translation

import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.window.DialogProperties
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ResolvedSetting
import dev.ipf.whitenoise.android.state.ScopedSettingEditRequest
import dev.ipf.whitenoise.android.ui.conversation.MeasuredPlaybackDialog
import dev.ipf.whitenoise.android.ui.settings.ScopedSettingPicker
import dev.ipf.whitenoise.android.ui.settings.SettingsChoice
import dev.ipf.whitenoise.android.ui.settings.SettingsExplainer
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.settings.SettingsRowContext
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.settings.scopedDefaultSubtitle
import dev.ipf.whitenoise.android.ui.settings.scopedDefaultTitle
import dev.ipf.whitenoise.android.ui.settings.valueLabel
import dev.ipf.whitenoise.android.ui.testing.exposePerformanceTestTags

/** One row shows automatic translation and its target, including an unavailable saved language. */
@Composable
internal fun ScopedTranslationSettingsLink(
    context: SettingsRowContext,
    automatic: ResolvedSetting<Boolean>,
    target: ResolvedSetting<String>,
    tag: String,
    onOpen: () -> Unit,
) {
    val provider = rememberTranslationProvider()
    val effectiveTarget = target.forTranslationProvider(provider)
    val targetAvailable = usableTarget(effectiveTarget.value)?.let(provider::showsLanguage) == true
    val value =
        when {
            !targetAvailable -> stringResource(R.string.translation_choose_language)
            automatic.value ->
                stringResource(
                    R.string.setting_value_with_detail,
                    stringResource(R.string.setting_on),
                    TRANSLATION_TARGET.valueLabel(effectiveTarget.value),
                )
            else -> stringResource(R.string.setting_off)
        }
    val customized = automatic.explicitValue != null || target.explicitValue != null
    val inherited = stringResource(R.string.setting_inherited_defaults)
    val summary =
        if (customized) {
            stringResource(R.string.setting_value_with_detail, value, stringResource(R.string.setting_custom))
        } else {
            value
        }
    SettingsLink(
        context = context,
        title = stringResource(R.string.chat_translation_settings),
        value = summary,
        onClick = onOpen,
        leading = { SettingsLeadingIcon(TRANSLATION_ENABLED.icon) },
        modifier = Modifier.testTag(tag).semantics { if (!customized) stateDescription = inherited },
    )
}

/** Brings the automatic mode, language and engine controls together at the selected scope. */
@Composable
internal fun ScopedTranslationSettingsPage(
    mode: ScopedSettingEditRequest<Boolean>,
    language: ScopedSettingEditRequest<String>,
    languageTag: String,
    onDismiss: () -> Unit,
    openLanguageOnEntry: Boolean = false,
) {
    MeasuredPlaybackDialog(
        origin = null,
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        var chooseLanguage by rememberSaveable { mutableStateOf(openLanguageOnEntry) }
        val provider = rememberTranslationProvider()
        val parent = language.parent.forTranslationProvider(provider)
        val target = language.explicit ?: parent.value
        SettingsScaffold(
            title = stringResource(R.string.chat_translation_settings),
            onBack = dismiss,
            modifier = Modifier.exposePerformanceTestTags(),
        ) {
            SettingsList {
                item("mode_heading") { SettingsSection(stringResource(R.string.translation_automatic)) }
                item("privacy") {
                    SettingsExplainer(stringResource(provider.disclosureResource()))
                }
                item("mode") { ScopedTranslationModeChoices(mode) }
                item("language") {
                    SettingsGroup {
                        row("target") { context ->
                            SettingsLink(
                                context = context,
                                title = stringResource(R.string.translation_target_language),
                                value = TRANSLATION_TARGET.valueLabel(target),
                                onClick = { chooseLanguage = true },
                                leading = { SettingsLeadingIcon(TRANSLATION_TARGET.icon) },
                                modifier = Modifier.testTag(languageTag),
                            )
                        }
                    }
                }
                item("engine") { ScopedTranslationSettingsFooter(target) }
            }
        }
        if (chooseLanguage) {
            ScopedSettingPicker(
                TRANSLATION_TARGET,
                language.copy(parent = parent, onDismiss = { chooseLanguage = false }),
            )
        }
    }
}

/** Each explicit mode remains separate from following the parent's current mode. */
@Composable
private fun ScopedTranslationModeChoices(request: ScopedSettingEditRequest<Boolean>) {
    SettingsGroup(Modifier.selectableGroup()) {
        row("default") { context ->
            SettingsChoice(
                context = context,
                title = scopedDefaultTitle(request.level),
                subtitle = scopedDefaultSubtitle(request, TRANSLATION_ENABLED.valueLabel(request.parent.value)),
                selected = request.explicit == null,
                onClick = { request.onSelect(null) },
            )
        }
        TRANSLATION_ENABLED.options.forEach { option ->
            row(option.value.toString()) { context ->
                SettingsChoice(
                    context = context,
                    title = stringResource(option.label),
                    selected = request.explicit == option.value,
                    onClick = { request.onSelect(option.value) },
                    modifier = Modifier.testTag("translation.mode.option.${option.value}"),
                )
            }
        }
    }
}
