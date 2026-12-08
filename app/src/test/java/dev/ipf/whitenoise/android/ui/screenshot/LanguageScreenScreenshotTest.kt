package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.settings.LanguageScreen
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Pins the language destination: one radio group of every shipped locale under the settings frame. */
@Config(qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class LanguageScreenScreenshotTest : ShotsComposeTest() {
    @Test fun languageLight() {
        render()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/language_screen_light.png")
    }

    /** Compose the production screen with an isolated app state and a no-op back callback. */
    private fun render() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = "missing-account",
            )
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false, amoled = false) {
                LanguageScreen(appState = appState, onBack = {})
            }
        }
    }
}
