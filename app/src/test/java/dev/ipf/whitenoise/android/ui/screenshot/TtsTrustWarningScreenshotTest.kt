package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.isDialog
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.audio.tts.TtsTrustWarningDialog
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Captures the warning shown before sending private text to an unverified engine. */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class TtsTrustWarningScreenshotTest : ShotsComposeTest() {
    @Test fun readAloudTrustWarningAmoled() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true, fontScale = 1f) {
                TtsTrustWarningDialog(onProceed = {}, onDismiss = {})
            }
        }
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/tts_trust_warning_amoled.png")
    }
}
