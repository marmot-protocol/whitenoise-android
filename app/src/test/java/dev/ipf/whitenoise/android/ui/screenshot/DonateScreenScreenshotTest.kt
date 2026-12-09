package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.settings.DonateScreen
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Donate with a prominent website action below the heart and support copy. */
@Config(qualifiers = "w360dp-h900dp-mdpi")
class DonateScreenScreenshotTest : ShotsComposeTest() {
    @Test fun donateLight() = capture("donate_light")

    /** Long translated text and enlarged fonts retain a reachable call to action. */
    @Test
    @Config(qualifiers = "de-w360dp-h900dp-mdpi")
    fun donateGermanLarge() = capture("donate_german_large", fontScale = 2f)

    /** RTL mirrors the shared top bar: the Back arrow and start-aligned title sit on the right. */
    @Test
    @Config(qualifiers = "ar-ldrtl-w360dp-h900dp-mdpi")
    fun donateRtl() = capture("donate_rtl")

    /** A refused browser hand-off keeps the call to action and reports a recoverable error. */
    @Test fun donateOpenFailed() = capture("donate_open_failed", openFailed = true)

    private fun capture(
        name: String,
        fontScale: Float = 1f,
        openFailed: Boolean = false,
    ) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalUriHandler provides
                    object : UriHandler {
                        override fun openUri(uri: String): Unit = throw IllegalArgumentException("No browser")
                    },
            ) {
                WhiteNoiseTheme(darkTheme = false, amoled = false, fontScale = fontScale) {
                    DonateScreen(onBack = {})
                }
            }
        }
        if (openFailed) composeRule.onNodeWithTag("donate.open").performClick()
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
