package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsScaledTheme
import dev.ipf.whitenoise.android.ui.settings.FirstRunSettingsAccess
import dev.ipf.whitenoise.android.ui.settings.LocalFirstRunSettings
import dev.ipf.whitenoise.android.ui.settings.SettingsHomeContent
import dev.ipf.whitenoise.android.ui.settings.settingsHomeState
import dev.ipf.whitenoise.android.updates.AppUpdateInfo
import org.junit.Test
import org.robolectric.annotation.Config

/** Settings available from first launch without a profile or an account. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class FirstRunSettingsScreenshotTest : ShotsComposeTest() {
    /** First launch follows the device theme. */
    @Test fun light() = capture("first_run_settings_light")

    /** Returning to Settings reflects the chosen AMOLED theme. */
    @Test fun amoled() = capture("first_run_settings_amoled", amoled = true)

    /** The first preference group remains readable at large type in RTL. */
    @Test fun rtlLargeText() = capture("first_run_settings_rtl_200", amoled = true, rtl = true)

    /** Render the signed-out Settings route with the selected display preferences. */
    private fun capture(
        name: String,
        amoled: Boolean = false,
        rtl: Boolean = false,
    ) {
        // Keep the installed version and distribution stable across CI builds.
        val updates = AppUpdateInfo("2026.12.21", null, null, null, null)
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = amoled,
                amoled = amoled,
                fontScale = if (rtl) 2f else 1f,
                layoutDirection = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                CompositionLocalProvider(LocalFirstRunSettings provides FirstRunSettingsAccess(runtimeReady = true)) {
                    SettingsHomeContent(
                        state = settingsHomeState(hasActiveAccount = false, selfUpdateEnabled = true),
                        account = null,
                        profileCount = 0,
                        appUpdateInfo = updates,
                        versionName = updates.installedVersion,
                        onBack = {},
                        onOpenShareConnect = {},
                        onAddProfile = {},
                        onSwitchProfile = {},
                        onOpenDetail = {},
                        onAppUpdateAction = {},
                    )
                }
            }
        }
        composeRule.onNodeWithText("Appearance").assertIsDisplayed()
        composeRule.onNodeWithText("Notifications").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
