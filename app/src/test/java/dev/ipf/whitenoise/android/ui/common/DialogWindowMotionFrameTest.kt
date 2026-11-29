package dev.ipf.whitenoise.android.ui.common

import android.view.Window
import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import dev.ipf.whitenoise.android.ui.design.rememberPopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A window attribute write relayouts the dialog window and a recomposition reruns its body; fades need neither. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class DialogWindowMotionFrameTest {
    @get:Rule val rule = createComposeRule()
    private var window: Window? = null
    private var attributeWrites = 0
    private var compositions = 0

    private fun render(content: @Composable () -> Unit) {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            WhiteNoiseTheme(darkTheme = true) {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) { content() }
            }
        }
    }

    @Composable
    private fun CaptureWindow() {
        val view = LocalView.current
        SideEffect { if (window == null) window = (view.parent as DialogWindowProvider).window }
    }

    /** Counts what reaches the window manager from here on; the dialog still receives every callback. */
    private fun countAttributeWrites() {
        val target = checkNotNull(window)
        val original = target.callback
        target.callback =
            object : Window.Callback by original {
                override fun onWindowAttributesChanged(attrs: WindowManager.LayoutParams) {
                    attributeWrites++
                    original.onWindowAttributesChanged(attrs)
                }
            }
    }

    @Composable
    private fun FullScreenBody() {
        val surface = rememberPopupSurfaceMotion(true, {})
        SideEffect { compositions++ }
        Box(Modifier.fillMaxSize().then(fullScreenSurfaceMotion(surface)))
    }

    @Test fun fullScreenFadeNeitherRewritesTheWindowNorRecomposesPerFrame() {
        render {
            Dialog({}, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
                CaptureWindow()
                FullScreenBody()
            }
        }
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
        countAttributeWrites()
        val settledCompositions = compositions
        // Mid-fade frames of the 280 ms open curve.
        repeat(8) { rule.mainClock.advanceTimeByFrame() }
        rule.runOnIdle {
            assertEquals(0, attributeWrites)
            assertEquals(settledCompositions, compositions)
            assertEquals(0f, checkNotNull(window).attributes.dimAmount)
        }
        rule.mainClock.advanceTimeBy(400)
        rule.runOnIdle {
            assertEquals(0, attributeWrites)
            // One recomposition when the fade settles and input opens.
            assertTrue(compositions - settledCompositions <= 1)
        }
    }

    @Test fun dimmedDialogStillDimsOnTheSurfaceClock() {
        render {
            AnimatedAlertDialog(
                onDismissRequest = {},
                confirmButton = { CaptureWindow() },
                text = { Text("Leave group?") },
            )
        }
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
        repeat(4) { rule.mainClock.advanceTimeByFrame() }
        val midOpen = rule.runOnIdle { checkNotNull(window).attributes.dimAmount }
        rule.mainClock.advanceTimeBy(400)
        val settled = rule.runOnIdle { checkNotNull(window).attributes.dimAmount }
        assertTrue("settled dim $settled", settled > 0f)
        assertTrue("mid-open dim $midOpen of $settled", midOpen > 0f && midOpen < settled)
    }
}
