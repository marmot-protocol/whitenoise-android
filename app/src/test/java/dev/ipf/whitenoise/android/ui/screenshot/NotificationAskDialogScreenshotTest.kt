package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.NotificationAskDialog
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Pins the explanation shown before Android's notification permission dialog (#4278). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class NotificationAskDialogScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Light explanation with both actions. */
    @Test
    fun notificationAskLight() {
        render()
        capture("light")
    }

    private fun render() {
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, density.fontScale),
                LocalLayoutDirection provides LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = false) {
                    NotificationAskDialog(onConfirm = {}, onDismiss = {})
                }
            }
        }
    }

    private fun capture(variant: String) {
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/notification_ask_$variant.png")
    }
}
