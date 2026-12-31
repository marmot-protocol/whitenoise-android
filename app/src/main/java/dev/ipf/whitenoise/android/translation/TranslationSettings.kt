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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.ChoiceDialog
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.settings.SettingsExplainer
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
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
    val provider = rememberTranslationProvider()
    val placeholder =
        when {
            allowDetection -> stringResource(R.string.translation_detect_language)
            else -> stringResource(R.string.translation_choose_language)
        }
    return remember(locale, placeholder, allowDetection, provider) {
        val catalog = OfflineTranslatorLanguageCatalog
        val candidates = if (allowDetection) catalog.sources else catalog.targets
        val codes = catalog.sortedByLabel(candidates.filter(provider::showsLanguage), locale)
        TranslationLanguageChoices(if (allowDetection) listOf("") + codes else codes) { code ->
            code.takeIf(provider::showsLanguage)?.let { catalog.label(it, locale) } ?: placeholder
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
 * Device-wide automatic translation, target language and provider in one settings group. The language link is the
 * [TranslationLanguagePicker]'s trigger and opens the language catalog page. Accounts and chats without their own
 * choice follow these. Selecting a translation app requires confirmation before the device changes providers.
 */
@Composable
internal fun TranslationGlobalSettingsContent(appState: WhiteNoiseAppState) {
    val provider = rememberTranslationProvider()
    val choice = appState.translationSettings(SettingScope.Device, provider).choice
    val preferences = rememberTranslationPreferences()
    var choosingProvider by rememberSaveable { mutableStateOf(false) }
    var pendingProvider by rememberSaveable { mutableStateOf<TranslationProvider?>(null) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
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
            translationTargetRow(choice.target.orEmpty()) {
                appState.updateTranslationTarget(SettingScope.Device, it)
            }
            translationProviderRow(provider) { choosingProvider = true }
        }
        if (choice.target?.takeIf(provider::showsLanguage) == null) {
            TranslationTargetRecovery(Modifier.padding(horizontal = WhiteNoiseSpacing.SettingsSectionInset))
        }
        if (provider == TranslationProvider.OFFLINE_TRANSLATOR) {
            SettingsExplainer(stringResource(R.string.translation_privacy_warning))
        }
    }
    if (choosingProvider) {
        TranslationProviderChooser(
            provider = provider,
            onDismiss = { choosingProvider = false },
            onSelect = {
                choosingProvider = false
                pendingProvider = it.takeUnless { selected -> selected == provider }
            },
        )
    }
    pendingProvider?.let { next ->
        ProviderChangeDialog(
            next = next,
            onSelect = {
                pendingProvider = null
                preferences.selectProvider(it)
            },
            onDismiss = { pendingProvider = null },
        )
    }
}

/** Open the language catalog for the device's default translation target. */
private fun SettingsGroupScope.translationTargetRow(
    target: String,
    onSelected: (String) -> Unit,
) {
    row("target") { rowContext ->
        val title = stringResource(R.string.translation_target_language)
        TranslationLanguagePicker(
            title = title,
            selected = target,
            onSelected = onSelected,
            asPage = true,
        ) { label, open ->
            SettingsLink(
                context = rowContext,
                title = title,
                value = label,
                onClick = open,
                modifier = Modifier.testTag("translation.target"),
                leading = { SettingsLeadingIcon(R.drawable.ic_language) },
            )
        }
    }
}

/** Show the current device provider and open the available translation apps. */
private fun SettingsGroupScope.translationProviderRow(
    provider: TranslationProvider,
    onClick: () -> Unit,
) {
    row("provider") { rowContext ->
        SettingsLink(
            context = rowContext,
            title = stringResource(R.string.translation_provider),
            value = provider.displayName(),
            onClick = onClick,
            modifier = Modifier.testTag("translation.provider"),
            leading = { SettingsLeadingIcon(R.drawable.ic_package_2) },
        )
    }
}

/** Show the current choice, the alternative and setup for the selected app. */
@Composable
private fun TranslationProviderChooser(
    provider: TranslationProvider,
    onDismiss: () -> Unit,
    onSelect: (TranslationProvider) -> Unit,
) {
    val providers = TranslationProvider.entries
    val labels = providers.associateWith { it.displayName() }
    ChoiceDialog(
        title = stringResource(R.string.translation_provider_question),
        values = providers,
        selected = provider,
        label = labels::getValue,
        onDismiss = onDismiss,
        onSelect = onSelect,
        highlightSelected = false,
        allowReselect = false,
        rowModifier = { Modifier.testTag("translation.provider_choice.${it.name.lowercase()}") },
        trailing = { choice ->
            if (choice == provider) {
                { TranslationProviderSetupAction(choice) }
            } else {
                null
            }
        },
    )
}

/** Ask before routing this device's translations to a different app. */
@Composable
private fun ProviderChangeDialog(
    next: TranslationProvider,
    onSelect: (TranslationProvider) -> Unit,
    onDismiss: () -> Unit,
) {
    val message =
        when (next) {
            TranslationProvider.PERFECT_OFFLINE_TRANSLATOR -> R.string.translation_perfect_switch_warning
            TranslationProvider.OFFLINE_TRANSLATOR -> R.string.translation_privacy_warning
        }
    ConfirmDialog(
        title = stringResource(R.string.translation_provider_switch_title, next.displayName()),
        message = stringResource(message),
        confirmLabel = stringResource(R.string.translation_provider_switch),
        onConfirm = { onSelect(next) },
        onDismiss = onDismiss,
        confirmTag = "translation.provider_switch",
        scrollTitleWithBody = true,
    )
}

/** Visible app name, independent of the installed package version. */
@Composable
private fun TranslationProvider.displayName(): String =
    stringResource(
        when (this) {
            TranslationProvider.OFFLINE_TRANSLATOR -> R.string.translation_provider_offline
            TranslationProvider.PERFECT_OFFLINE_TRANSLATOR -> R.string.translation_provider_perfect
        },
    )

/** Each app retains its own disclosure. */
internal fun TranslationProvider.disclosureResource(): Int =
    when (this) {
        TranslationProvider.OFFLINE_TRANSLATOR -> R.string.translation_privacy_warning
        TranslationProvider.PERFECT_OFFLINE_TRANSLATOR -> R.string.translation_perfect_privacy_warning
    }

/** Keeps recovery for unavailable targets and the engine action next to the scoped target choice. */
@Composable
internal fun ScopedTranslationSettingsFooter(target: String) {
    val context = LocalContext.current
    val provider = rememberTranslationProvider()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
        if (usableTarget(target)?.takeIf(provider::showsLanguage) == null) {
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
        stringResource(
            if (rememberTranslationProvider() == TranslationProvider.PERFECT_OFFLINE_TRANSLATOR) {
                R.string.translation_perfect_unsupported_language
            } else {
                R.string.translation_unsupported_target
            },
        ),
        modifier = modifier.testTag("translation.target_recovery"),
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
    )
}
