package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.onNodeWithTag
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.settings.SignOutProgressDialog
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** The blocking teardown surface is visible while sign-out owns interaction. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class SettingsSignOutScreenshotTest : ShotsComposeTest() {
    /** The light-theme progress indicator remains readable while it owns interaction. */
    @Test fun signOutProgressLight() = capture(name = "settings_sign_out_progress_light")

    private fun capture(name: String) {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false, amoled = false) { SignOutProgressDialog() }
        }
        composeRule.mainClock.advanceTimeBy(500)
        composeRule.onNodeWithTag("settings.sign_out_progress").captureRoboImage("src/test/snapshots/$name.png")
    }
}
