package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.settings.LanguageScreen
import org.junit.Test
import org.robolectric.annotation.Config

/** Pins the language destination: one radio group of every shipped locale under the settings frame. */
@Config(qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class LanguageScreenScreenshotTest : ShotsComposeTest() {
    @Test fun languageLight() {
        ShotsSettingsFixtures.clearedPrefs()
        val appState = ShotsSettingsFixtures.settingsAppState()
        composeRule.setThemedContent { LanguageScreen(appState = appState, onBack = {}) }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/language_screen_light.png")
    }
}
