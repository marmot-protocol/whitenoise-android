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

    /** AMOLED, right-to-left and 200% text, where the radio, label and preview button must still fit the row. */
    @Test fun amoledLargeRtl() {
        capture("vibration_pattern_dialog_amoled_large_rtl", dark = true, amoled = true, rtl = true, fontScale = 2f)
    }

    /** Renders the dialog with Short selected and captures the dialog window as [name]. */
    private fun capture(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
    ) {
        composeRule.setContent {
            // The dialog window has its own density, so text scales through the theme's typography.
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = fontScale, rtl = rtl) {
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
