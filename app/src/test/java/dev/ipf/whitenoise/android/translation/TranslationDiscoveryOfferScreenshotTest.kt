package dev.ipf.whitenoise.android.translation

import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** The one-time translation offer, with the provider logging notice, in light and dark themes. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class TranslationDiscoveryOfferScreenshotTest : ShotsComposeV2Test() {
    @Test fun light() = capture("translation_offer_light", dark = false)

    @Test fun dark() = capture("translation_offer_dark", dark = true)

    private fun capture(
        name: String,
        dark: Boolean,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = false, fontScale = 1f, rtl = false) {
                TranslationDiscoveryOfferDialog(onEnable = {}, onDecline = {})
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
