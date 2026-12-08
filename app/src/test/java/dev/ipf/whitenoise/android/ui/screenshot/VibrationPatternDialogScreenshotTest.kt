package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.isDialog
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.ui.group.VibrationPatternDialog
import org.junit.Test
import org.robolectric.annotation.Config

/** The vibration pattern dialog draws the shared choice row with a trailing preview button (#4064). */
@Config(qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class VibrationPatternDialogScreenshotTest : ShotsComposeTest() {
    @Test fun light() = capture("vibration_pattern_dialog_light")

    /** Renders the dialog with Short selected and captures the dialog window as [name]. */
    private fun capture(name: String) {
        composeRule.setContent {
            ShotsTheme(darkTheme = false, amoled = false, fontScale = 1f) {
                VibrationPatternDialog(
                    currentPattern = ConversationVibrationPattern.SHORT,
                    onDismiss = {},
                    onSelect = {},
                )
            }
        }
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/$name.png")
    }
}
