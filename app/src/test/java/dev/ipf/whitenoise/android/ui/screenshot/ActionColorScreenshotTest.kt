package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.AppThemeMode
import dev.ipf.whitenoise.android.state.BubbleTheme
import dev.ipf.whitenoise.android.state.updateActionColor
import dev.ipf.whitenoise.android.ui.settings.ActionColorScreen
import org.junit.Test
import org.robolectric.annotation.Config

/** The Action colour editor with a saved blue accent, plus the fixed-colours notice AMOLED shows instead. */
@Config(qualifiers = "w360dp-h900dp-mdpi")
class ActionColorScreenshotTest : ShotsComposeTest() {
    /** Light editor with the saved accent selected and previewed. */
    @Test fun actionColorLight() = capture("action_color_light.png", AppThemeMode.Light, ShotsLook.Light)

    /** Dark editor with the saved accent selected and previewed. */
    @Test fun actionColorDark() = capture("action_color_dark.png", AppThemeMode.Dark, ShotsLook.Dark)

    @Test fun actionColorAmoled() = capture("action_color_amoled.png", AppThemeMode.Amoled, ShotsLook.Amoled)

    private fun capture(
        name: String,
        mode: AppThemeMode,
        look: ShotsLook,
    ) {
        val appState =
            ShotsSettingsFixtures.settingsAppState(activeAccountRef = "alice").also {
                it.updateThemeMode(mode)
                it.updateActionColor(BubbleTheme.Light, SAVED_ACCENT)
                it.updateActionColor(BubbleTheme.Dark, SAVED_ACCENT)
            }
        composeRule.setThemedContent(look) { ActionColorScreen(appState = appState, onBack = {}) }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name")
    }

    private companion object {
        const val SAVED_ACCENT = 0xFF1D4ED8L
    }
}
