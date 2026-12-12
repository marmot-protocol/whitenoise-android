package dev.ipf.whitenoise.android.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.settings.AppearanceScreen
import dev.ipf.whitenoise.android.ui.settings.LanguageScreen
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.labelRes
import dev.ipf.whitenoise.android.ui.settings.languageOptions

private enum class FirstRunSettingsPage { Home, Appearance, Language }

/** Keeps device preferences available before account creation, including across a language change. */
@Composable
@Suppress("FunctionNaming")
internal fun FirstRunSettings(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
) {
    var page by rememberSaveable { mutableStateOf(FirstRunSettingsPage.Home) }
    val back: () -> Unit = {
        if (page == FirstRunSettingsPage.Home) onBack() else page = FirstRunSettingsPage.Home
    }
    BackHandler(onBack = back)
    when (page) {
        FirstRunSettingsPage.Home -> FirstRunSettingsHome(appState, back) { page = it }
        FirstRunSettingsPage.Appearance ->
            AppearanceScreen(
                appState = appState,
                onBack = back,
                onOpenActionColor = null,
                onOpenChatBubbleColors = null,
            )
        FirstRunSettingsPage.Language -> LanguageScreen(appState, onBack = back)
    }
}

/** Show the current device preferences alongside the same icons and labels used in Settings. */
@Composable
@Suppress("FunctionNaming")
private fun FirstRunSettingsHome(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
    onOpen: (FirstRunSettingsPage) -> Unit,
) {
    val language = languageOptions.firstOrNull { it.tag == appState.languageTag } ?: languageOptions.first()
    SettingsScaffold(title = stringResource(R.string.settings), onBack = onBack, prominentTitle = true) {
        SettingsList {
            item {
                SettingsGroup {
                    row("appearance") { context ->
                        SettingsLink(
                            context = context,
                            title = stringResource(R.string.appearance),
                            value = stringResource(appState.themeMode.labelRes),
                            onClick = { onOpen(FirstRunSettingsPage.Appearance) },
                            leading = { SettingsLeadingIcon(R.drawable.ic_settings_contrast) },
                        )
                    }
                    row("language") { context ->
                        SettingsLink(
                            context = context,
                            title = stringResource(R.string.language),
                            value = stringResource(language.labelRes),
                            onClick = { onOpen(FirstRunSettingsPage.Language) },
                            explanation = stringResource(R.string.explanation_organize_hub_language),
                            leading = { SettingsLeadingIcon(R.drawable.ic_language) },
                        )
                    }
                }
            }
        }
    }
}
