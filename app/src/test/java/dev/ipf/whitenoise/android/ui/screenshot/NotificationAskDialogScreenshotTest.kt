package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.NotificationAskDialog
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Pins the explanation shown before Android's notification permission dialog (#4278). */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class NotificationAskDialogScreenshotTest : ShotsComposeTest() {
    @Test fun notificationAskLight() {
        render(darkTheme = false)
        capture("light")
    }

    /** At double font scale in RTL the body and both actions wrap without clipping. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h780dp-mdpi")
    fun notificationAskAmoledRtlLargeFont() {
        render(darkTheme = true, amoled = true, rtl = true)
        capture("amoled_rtl_large_font")
    }

    private fun render(
        darkTheme: Boolean,
        amoled: Boolean = false,
        rtl: Boolean = false,
    ) {
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, if (rtl) 2f else density.fontScale),
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = darkTheme, amoled = amoled) {
                    NotificationAskDialog(onConfirm = {}, onDismiss = {})
                }
            }
        }
    }

    private fun capture(variant: String) {
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/notification_ask_$variant.png")
    }
}
