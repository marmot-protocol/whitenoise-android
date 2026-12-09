package dev.ipf.whitenoise.android.ui.group

import androidx.compose.material3.Surface
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual regression coverage for the descriptive Group Info edit title. */
@Config(qualifiers = "en-w360dp-h100dp-mdpi")
class GroupEditTopBarScreenshotTest : ShotsComposeTest() {
    @Test fun descriptiveTitleLight() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                Surface {
                    GroupEditScaffold(onBack = {})
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/group_edit_top_bar_light.png")
    }
}
