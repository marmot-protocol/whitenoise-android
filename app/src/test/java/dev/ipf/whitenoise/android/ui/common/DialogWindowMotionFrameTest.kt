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
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.design.rememberPopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.setUiOtherContent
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
    private var surface: PopupSurfaceMotion? = null
    private val presence get() = checkNotNull(surface).presence.value

    private fun render(content: @Composable () -> Unit) {
        rule.mainClock.autoAdvance = false
        rule.setUiOtherContent(darkTheme = true) {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) { content() }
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
        val motion = rememberPopupSurfaceMotion(true, {})
        SideEffect {
            surface = motion
            compositions++
        }
        Box(Modifier.fillMaxSize().then(fullScreenSurfaceMotion(motion)))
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
        val openingCompositions = compositions
        // Mid-fade frames of the 280 ms open curve.
        repeat(8) { rule.mainClock.advanceTimeByFrame() }
        rule.runOnIdle {
            assertTrue("mid-fade presence $presence", presence > 0f && presence < 1f)
            assertEquals(0, attributeWrites)
            assertEquals(openingCompositions, compositions)
            assertEquals(0f, checkNotNull(window).attributes.dimAmount)
            assertEquals(0, checkNotNull(window).attributes.windowAnimations)
        }
        rule.mainClock.advanceTimeBy(400)
        rule.runOnIdle {
            assertEquals(1f, presence)
            assertEquals(0, attributeWrites)
            // The fade settling and input opening recompose the body, at most once each.
            val settling = compositions - openingCompositions
            assertTrue("settling compositions $settling", settling in 1..2)
        }
    }

    /** Dialog dim is applied once on attach with zero per-frame WindowManager relayouts while opening. */
    @Test fun dimmedDialogSetsDimOnceWithoutPerFrameWindowWrites() {
        render {
            AnimatedAlertDialog(
                onDismissRequest = {},
                confirmButton = { CaptureWindow() },
                text = { Text("Leave group?") },
            )
        }
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
        val initialDim = rule.runOnIdle { checkNotNull(window).attributes.dimAmount }
        countAttributeWrites()
        repeat(8) { rule.mainClock.advanceTimeByFrame() }
        val midOpen = rule.runOnIdle { checkNotNull(window).attributes.dimAmount }
        val midOpenWrites = attributeWrites
        rule.mainClock.advanceTimeBy(400)
        val settled = rule.runOnIdle { checkNotNull(window).attributes.dimAmount }
        assertTrue("settled dim $settled", settled > 0f)
        assertEquals("dim must stay constant from attach without per-frame IPCs", initialDim, midOpen, 0.0001f)
        assertEquals("settled dim must match attach dim", initialDim, settled, 0.0001f)
        assertEquals("DialogWindowMotion must not relayout the window per animation frame", 0, midOpenWrites)
    }
}
