package dev.ipf.whitenoise.android.ui.common

import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.design.rememberPopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.screenshot.POPUP_SOURCE_ROW_TAG
import dev.ipf.whitenoise.android.ui.screenshot.PopupSourceRow
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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

    /**
     * Moving the source row while a dialog is settled invalidates the source once at dismiss start so the dialog falls
     * back to its native in-place fade instead of morphing back to stale source bounds.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Suppress("LongMethod")
    @Test
    fun staleSourceOnSettledDialogDismissFallsBackToInPlaceFade() {
        var shown by mutableStateOf(false)
        var activation by mutableStateOf<PopupSourceActivation?>(null)
        var sourceBottom by mutableIntStateOf(24)
        var dismissals = 0
        render {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                SettingsGroup(Modifier.padding(bottom = sourceBottom.dp)) {
                    row("read-aloud") { rowContext ->
                        PopupSourceRow(
                            context = rowContext,
                            sourceOwner = "read-aloud",
                            sourceActivation = activation,
                            onSourceActivated = { activation = it },
                            onClick = { shown = true },
                        )
                    }
                }
            }
            if (shown) {
                WhiteNoiseAlertDialog(
                    source = activation,
                    onDismissRequest = {
                        dismissals++
                        shown = false
                    },
                    title = { Text("Read aloud") },
                    confirmButton = {
                        CaptureWindow()
                        val current = this
                        SideEffect { surface = current }
                        TextButton(onClick = dismiss, enabled = acceptsInput) { Text("Cancel") }
                    },
                )
            }
        }
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
        rule.onNodeWithTag(POPUP_SOURCE_ROW_TAG).performClick()
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
        assertNotNull("Source row must capture activation", activation)
        awaitConversationCondition(timeoutMs = 5_000) {
            rule.runOnUiThread { rule.mainClock.scheduler.runCurrent() }
            rule.waitForIdle()
            surface != null && window != null
        }
        // Supply the fullscreen layout traversal after MATCH_PARENT admission so the source morph settles.
        rule.runOnIdle {
            val dialogWindow = checkNotNull(window)
            assertEquals(WindowManager.LayoutParams.MATCH_PARENT, dialogWindow.attributes.width)
            assertEquals(WindowManager.LayoutParams.MATCH_PARENT, dialogWindow.attributes.height)
            val decor = dialogWindow.decorView
            decor.requestLayout()
            decor.measure(
                View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(780, View.MeasureSpec.EXACTLY),
            )
            decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
        }
        repeat(4) {
            rule.mainClock.advanceTimeByFrame()
            rule.waitForIdle()
        }
        rule.mainClock.advanceTimeBy(APP_MOTION_OPEN_MILLIS.toLong() + 64)
        rule.onNodeWithText("Cancel").assertIsEnabled()
        assertEquals(1f, presence, 0f)
        assertEquals(WindowManager.LayoutParams.MATCH_PARENT, checkNotNull(window).attributes.height)

        // Move the underlying source row while the dialog is settled without repositioning the dialog itself.
        rule.runOnIdle {
            sourceBottom = 48
            Snapshot.sendApplyNotifications()
        }
        repeat(2) {
            rule.mainClock.advanceTimeByFrame()
            rule.waitForIdle()
        }
        assertFalse("Moved source row must no longer be current", activation!!.isCurrent())

        // Dismissing the settled dialog must re-check source.isCurrent() once and fall back to an in-place fade.
        rule.onNodeWithText("Cancel").performClick()
        rule.mainClock.advanceTimeBy((APP_MOTION_CLOSE_MILLIS / 2).toLong())
        rule.waitForIdle()
        assertTrue("Dialog must still be fading out mid-exit (presence=$presence)", presence > 0f && presence < 1f)
        assertFalse("Stale source must not reclaim contour on dismiss", activation!!.ownsContour)
        assertNotEquals(
            "Stale source dismiss must restore native dialog window height instead of staying MATCH_PARENT",
            WindowManager.LayoutParams.MATCH_PARENT,
            checkNotNull(window).attributes.height,
        )
        rule.mainClock.advanceTimeBy(APP_MOTION_CLOSE_MILLIS.toLong() + 64)
        rule.onNode(isDialog()).assertDoesNotExist()
        assertEquals(1, dismissals)
    }
}
