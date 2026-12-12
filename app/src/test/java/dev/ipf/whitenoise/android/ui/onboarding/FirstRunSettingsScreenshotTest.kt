package dev.ipf.whitenoise.android.ui.onboarding

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.AppThemeMode
import dev.ipf.whitenoise.android.state.RecordingIdentityLoginCalls
import dev.ipf.whitenoise.android.state.signInTestAppState
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsScaledTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Settings available from first launch without a profile or an account. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class FirstRunSettingsScreenshotTest : ShotsComposeTest() {
    /** First launch follows the device theme. */
    @Test fun light() = capture("first_run_settings_light")

    /** Returning to Settings reflects the chosen AMOLED theme. */
    @Test fun amoled() = capture("first_run_settings_amoled", amoled = true)

    /** Both preference rows and their current values fit at large type in RTL. */
    @Test fun rtlLargeText() = capture("first_run_settings_rtl_200", amoled = true, rtl = true)

    /** Render the signed-out Settings route with the selected display preferences. */
    private fun capture(
        name: String,
        amoled: Boolean = false,
        rtl: Boolean = false,
    ) {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val state = signInTestAppState(app, RecordingIdentityLoginCalls(loginFails = { error("unexpected sign-in") }))
        if (amoled) state.updateThemeMode(AppThemeMode.Amoled)
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = amoled,
                amoled = amoled,
                fontScale = if (rtl) 2f else 1f,
                layoutDirection = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                FirstRunSettings(state, onBack = {})
            }
        }
        composeRule.onNodeWithText("Appearance").assertIsDisplayed()
        composeRule.onNodeWithText("Language").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
