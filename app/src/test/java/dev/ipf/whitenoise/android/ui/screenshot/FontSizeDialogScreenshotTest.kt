package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.onNodeWithTag
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.AppFontScale
import dev.ipf.whitenoise.android.state.BubbleTheme
import dev.ipf.whitenoise.android.ui.settings.FontSizeDialog
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class FontSizeDialogScreenshotTest : ShotsComposeTest() {
    @get:Rule val clock = ShotsClockRule()

    @Test fun smallLight() = capture(AppFontScale.Small, BubbleTheme.Light)

    @Test fun defaultDark() = capture(AppFontScale.Default, BubbleTheme.Dark)

    @Test fun largeAmoled() = capture(AppFontScale.Large, BubbleTheme.Amoled)

    private fun capture(
        scale: AppFontScale,
        theme: BubbleTheme,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(
                darkTheme = theme != BubbleTheme.Light,
                amoled = theme == BubbleTheme.Amoled,
                fontScale = scale.factor,
            ) {
                FontSizeDialog(
                    selected = scale,
                    onSelect = {},
                    onDismiss = {},
                    theme = theme,
                    mineArgb = null,
                    otherArgb = null,
                )
            }
        }
        composeRule.onNodeWithTag("font_size.preview").assertExists()
        composeRule
            .onNodeWithTag("font_size.dialog")
            .captureRoboImage("src/test/snapshots/font_size_${scale.name}_${theme.name}.png")
    }
}
