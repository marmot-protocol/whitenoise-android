package dev.ipf.whitenoise.android.ui.settings

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class SettingsRouteCloseAndroidTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun restoredSettingsPaintsTheOutgoingFrameBeforeChatsSettles() {
        val depth = mutableIntStateOf(1)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                val route = depth.intValue
                val motion =
                    rememberRouteMotionModifier(
                        target = route,
                        depth = route,
                        ownerKey = Unit,
                        animationsEnabled = true,
                        topLevelBubble = true,
                    )
                Box(Modifier.fillMaxSize().then(motion).background(if (route == 1) Color.Red else Color.Blue))
            }
        }
        rule.mainClock.advanceTimeByFrame()
        assertEquals(Color.Red, centerPixel())

        rule.runOnIdle { depth.intValue = 0 }
        rule.mainClock.advanceTimeBy(80)
        assertTrue("The closing window still contains the outgoing Settings frame", centerPixel().red > 0.1f)

        rule.mainClock.advanceTimeBy(SETTINGS_BUBBLE_CLOSE_MILLIS.toLong())
        assertEquals(Color.Blue, centerPixel())
    }

    private fun centerPixel(): Color {
        val pixels = rule.onRoot().captureToImage().toPixelMap()
        return pixels[pixels.width / 2, pixels.height / 2]
    }
}
