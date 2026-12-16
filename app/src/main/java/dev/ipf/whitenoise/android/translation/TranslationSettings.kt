@file:Suppress("FunctionNaming") // Unit-returning Compose controls use the established PascalCase convention.

package dev.ipf.whitenoise.android.translation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.settings.SettingsExplainer
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsSwitch
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * The one source of picker entries: detection plus catalog sources, or catalog targets only. Empty or
 * unsupported values read as "Detect language" or "Choose a language" rather than as a raw engine code.
 */
@Composable
internal fun rememberTranslationLanguageChoices(allowDetection: Boolean): TranslationLanguageChoices {
    val locale = LocalConfiguration.current.locales[0]
    val placeholder =
        when {
            allowDetection -> stringResource(R.string.translation_detect_language)
            else -> stringResource(R.string.translation_choose_language)
        }
    return remember(locale, placeholder, allowDetection) {
        val catalog = OfflineTranslatorLanguageCatalog
        val codes = catalog.sortedByLabel(if (allowDetection) catalog.sources else catalog.targets, locale)
        TranslationLanguageChoices(if (allowDetection) listOf("") + codes else codes) { code ->
            catalog.label(code, locale) ?: placeholder
        }
    }
}

/**
 * A target-language choice that opens the searchable language sheet, or with [asPage] the catalog page Settings
 * uses (#4094). [trigger] draws the control that opens it from the selected language's label, so a settings list can
 * use its link row while a dialog keeps the default text button. Language choices are not a claim that the
 * corresponding pack is installed.
 */
@Composable
internal fun TranslationLanguagePicker(
    title: String,
    selected: String,
    onSelected: (String) -> Unit,
    allowDetection: Boolean = false,
    asPage: Boolean = false,
    trigger: @Composable (label: String, open: () -> Unit) -> Unit = { label, open ->
        TextButton(onClick = open) { Text("$title: $label") }
    },
) {
    var expanded by remember { mutableStateOf(false) }
    val choices = rememberTranslationLanguageChoices(allowDetection)
    Box {
        trigger(choices.label(selected)) { expanded = true }
        if (expanded && asPage) {
            TranslationLanguagePickerPage(
                title = title,
                choices = choices,
                selected = selected,
                onDismiss = { expanded = false },
                onSelect = {
                    onSelected(it)
                    expanded = false
                },
            )
        } else if (expanded) {
            TranslationLanguagePickerSheet(
                title = title,
                choices = choices,
                selected = selected,
                onDismiss = { expanded = false },
                onSelect = {
                    onSelected(it)
                    expanded = false
                },
            )
        }
    }
}

/**
 * The device's automatic translation as settings rows: the provider disclosure, then one group with the
 * automatic switch and a target-language link whose value names the current target. The link is the
 * [TranslationLanguagePicker]'s trigger and opens the language catalog page. Accounts and chats without their own
 * choice follow these. Recovery for an unusable target and the engine action follow the group.
 */
@Composable
internal fun TranslationGlobalSettingsContent(appState: WhiteNoiseAppState) {
    val choice = appState.translationSettings(SettingScope.Device).choice
    val context = LocalContext.current
    val targetTitle = stringResource(R.string.translation_target_language)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
        SettingsExplainer(stringResource(R.string.translation_privacy_warning))
        SettingsGroup {
            row("automatic") { rowContext ->
                SettingsSwitch(
                    context = rowContext,
                    title = stringResource(R.string.translation_automatic),
                    checked = choice.enabled,
                    onCheckedChange = { appState.updateTranslationEnabled(SettingScope.Device, it) },
                    modifier = Modifier.testTag("translation.automatic"),
                    leading = { SettingsLeadingIcon(R.drawable.ic_translate) },
                )
            }
            row("target") { rowContext ->
                TranslationLanguagePicker(
                    title = targetTitle,
                    selected = choice.target.orEmpty(),
                    onSelected = { appState.updateTranslationTarget(SettingScope.Device, it) },
                    asPage = true,
                ) { label, open ->
                    SettingsLink(
                        context = rowContext,
                        title = targetTitle,
                        value = label,
                        onClick = open,
                        modifier = Modifier.testTag("translation.target"),
                        leading = { SettingsLeadingIcon(R.drawable.ic_language) },
                    )
                }
            }
        }
        if (choice.target == null) {
            TranslationTargetRecovery(Modifier.padding(horizontal = WhiteNoiseSpacing.SettingsSectionInset))
        }
        Box(Modifier.padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)) {
            OfflineTranslatorEngineAction(onOpen = { openOfflineTranslator(context) })
        }
    }
}

/**
 * Below a chat's settings rows: the device screen's recovery when the chat's target left the catalog, and the
 * Offline Translator action. Nothing shows before the chat's account loads.
 */
@Composable
internal fun TranslationChatSettingsFooter(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
) {
    val scope = appState.translationScope(controller.boundAccountRef, controller.group.groupIdHex) ?: return
    val target = appState.translationSettings(scope).choice.target
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
        if (target == null) {
            TranslationTargetRecovery(Modifier.padding(horizontal = WhiteNoiseSpacing.SettingsSectionInset))
        }
        Box(Modifier.padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)) {
            OfflineTranslatorEngineAction(onOpen = { openOfflineTranslator(context) })
        }
    }
}

/**
 * Explicit recovery for a saved target outside the catalog, shown instead of a silent substitute. [modifier] puts it
 * on the caller's content line.
 */
@Composable
private fun TranslationTargetRecovery(modifier: Modifier = Modifier) {
    Text(
        stringResource(R.string.translation_unsupported_target),
        modifier = modifier.testTag("translation.target_recovery"),
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
    )
}
