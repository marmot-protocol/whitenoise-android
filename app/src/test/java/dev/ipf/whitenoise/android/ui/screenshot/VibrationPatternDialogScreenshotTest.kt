package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.ui.group.VibrationPatternDialog
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The vibration pattern dialog draws the shared choice row with a trailing preview button (#4064). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class VibrationPatternDialogScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    /** Light theme at the default font scale. */
    @Test fun light() = capture("vibration_pattern_dialog_light")

    /** Renders the dialog with Short selected and captures the dialog window as [name]. */
    private fun capture(name: String) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = false, amoled = false, fontScale = 1f) {
                    VibrationPatternDialog(
                        currentPattern = ConversationVibrationPattern.SHORT,
                        onDismiss = {},
                        onSelect = {},
                    )
                }
            }
        }
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/$name.png")
    }
}
