package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.settings.SETTINGS_HOME_CONTENT_TAG
import dev.ipf.whitenoise.android.ui.settings.SettingsHomeContent
import dev.ipf.whitenoise.android.ui.settings.SettingsSearchEligibility
import dev.ipf.whitenoise.android.ui.settings.prepareSettingsSearch
import dev.ipf.whitenoise.android.ui.settings.searchSettings
import dev.ipf.whitenoise.android.ui.settings.settingsHomeState
import dev.ipf.whitenoise.android.ui.settings.settingsSearchCatalog
import dev.ipf.whitenoise.android.updates.AppUpdateInfo
import org.junit.Test
import org.robolectric.annotation.Config

/** Actual Settings toolbar/field/result components; no painted/prototype UI. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class SettingsSearchScreenshotTest : ShotsComposeTest() {
    @Test fun resultsLight() = capture("settings_search_results_light", "font", false)

    @Test fun expandedEmpty() = capture("settings_search_expanded_empty", "", true)

    @Test fun noResults() = capture("settings_search_no_results", "no matching setting", false)

    @Test fun resultsRtl() = capture("settings_search_results_rtl", "font", true, rtl = true)

    @Test fun resultsLargeFont() = capture("settings_search_results_large_font", "font", false, fontScale = 2f)

    private fun capture(
        name: String,
        query: String,
        dark: Boolean,
        rtl: Boolean = false,
        fontScale: Float = 1f,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val documents =
            prepareSettingsSearch(
                settingsSearchCatalog(),
                SettingsSearchEligibility(true, true, false, true),
                context::getString,
            )
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = dark,
                amoled = false,
                fontScale = fontScale,
                layoutDirection = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                SettingsHomeContent(
                    state = settingsHomeState(false, false),
                    account = null,
                    profileCount = 0,
                    appUpdateInfo = AppUpdateInfo("1.0.0", null, null, null, null),
                    versionName = "1.0.0",
                    onBack = {},
                    onOpenShareConnect = {},
                    onAddProfile = {},
                    onSwitchProfile = {},
                    onOpenDetail = {},
                    onAppUpdateAction = {},
                    searchOpen = true,
                    searchQuery = query,
                    searchResults = searchSettings(documents, query),
                )
            }
        }
        composeRule.onNodeWithTag(SETTINGS_HOME_CONTENT_TAG).captureRoboImage("src/test/snapshots/$name.png")
    }
}
