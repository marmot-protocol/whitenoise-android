@file:Suppress("FunctionNaming") // Unit-returning Compose controls use the established PascalCase convention.

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.translation.TranslationGlobalSettingsContent

/** Opens the device's translation controls from its Settings route. */
@Composable
internal fun TranslationSettingsScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
) {
    SettingsScaffold(title = stringResource(R.string.translation_title), onBack = onBack) {
        SettingsList { item(key = "search.TranslationSettings.1") { TranslationGlobalSettingsContent(appState) } }
    }
}
