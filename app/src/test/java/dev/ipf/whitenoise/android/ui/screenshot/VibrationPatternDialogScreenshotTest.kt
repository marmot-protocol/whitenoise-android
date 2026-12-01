package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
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

    /** AMOLED, right-to-left and 200% text, where the radio, label and preview button must still fit the row. */
    @Test fun amoledLargeRtl() =
        capture("vibration_pattern_dialog_amoled_large_rtl", dark = true, amoled = true, rtl = true, fontScale = 2f)

    /** Renders the dialog with Short selected and captures the dialog window as [name]. */
    private fun capture(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
    ) {
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, fontScale),
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = dark, amoled = amoled) {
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
