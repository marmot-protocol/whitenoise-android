package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * Tapping Edit shows motion on the first frames even while a cold soft keyboard has not started
 * rising: the bubble widens toward the composer and the popup chrome starts dismissing, while the
 * vertical descent waits for the keyboard so the bubble never plunges to the closed composer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerEditStartCoverageTest {
    @get:Rule val composeRule = createComposeRule()

    /** With no IME inset at all, the first three frames (about 50 ms) move the bubble sideways and part the chrome. */
    @Test
    fun editFlightMovesWithinThreeFramesWhileColdKeyboardWakes() {
        val sendMotion = ComposerSendMotion()
        val editingId = mutableStateOf<String?>(null)
        val observed = mutableListOf<ComposerEditFlightGeometry>()
        val (motion, layout) = mountEditHost(sendMotion, editingId, observed)
        val frame = Rect(120f, 120f, 340f, 190f)
        val source = editSource(frame, layout)
        sendMotion.sourceFill = Color.DarkGray
        sendMotion.sourceTopRadius = 24f
        sendMotion.sourceBottomRadius = 24f
        // The long-press menu hands its chrome layer over at these bounds.
        motion.menuChromeBounds = Rect(40f, 220f, 320f, 280f)

        composeRule.publishEditMotionState {
            editingId.value = source.messageIdHex
            assertTrue(motion.start(source))
            motion.attachHandoffScrim(Color.Black)
        }
        repeat(3) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            composeRule.onRoot().captureToImage()
        }

        val drawn = checkNotNull(observed.lastOrNull()) { "The edit overlay must draw on the first frames" }
        assertEquals("Vertical flight still waits for the keyboard", 0f, drawn.progress, 0.001f)
        assertEquals("The bubble does not plunge toward the closed composer", frame.top, drawn.bounds.top, 0.5f)
        assertTrue(
            "The bubble starts widening toward the composer within three frames, drew ${drawn.bounds}",
            abs(drawn.bounds.left - frame.left) > 1f,
        )
        assertTrue("Popup chrome starts dismissing within three frames", motion.chromeDismissProgress > 0f)
        val menuChrome = checkNotNull(motion.menuChromeLayer)
        assertTrue("Popup chrome draws fading within three frames, alpha ${menuChrome.alpha}", menuChrome.alpha < 1f)
        assertTrue("Scrim softens within three frames", drawn.scrimAlpha < EDIT_HANDOFF_SCRIM_ALPHA)
    }

    /** After the chrome fades, a cold keyboard must not leave the bubble parked until the wake timeout. */
    @Test
    fun coldEditKeepsMovingThroughTheWakeWindowAndFallsBackWhenTheKeyboardNeverAppears() {
        val send = ComposerSendMotion()
        val editing = mutableStateOf<String?>(null)
        val frames = mutableListOf<ComposerEditFlightGeometry>()
        val (motion, layout) = mountEditHost(send, editing, frames)
        val source = editSource(Rect(120f, 120f, 340f, 190f), layout)
        motion.imeMetricsProvider = { EditImeMetrics(0, 0, navBottomPx = 0, heldImeBottomPx = null) }
        composeRule.publishEditMotionState {
            editing.value = source.messageIdHex
            assertTrue(motion.start(source))
        }
        composeRule.mainClock.advanceTimeBy(80)
        composeRule.onRoot().captureToImage()
        var previous = frames.last().bounds.top
        repeat(6) {
            composeRule.mainClock.advanceTimeBy(96)
            composeRule.onRoot().captureToImage()
            val top = frames.last().bounds.top
            assertTrue("No vertical motion between samples $previous and $top", abs(top - previous) >= 1f)
            previous = top
        }
        composeRule.mainClock.advanceTimeBy(64)
        assertEquals("Still awaiting the keyboard at 720 ms", 0f, motion.handoffProgress, 0f)
        composeRule.mainClock.advanceTimeBy(112)
        motion.assertDescentInProgress()
        composeRule.mainClock.advanceTimeBy(400)
        assertFalse("The direct fallback must complete without a keyboard", motion.hidesEditorText)
    }

    /** The menu's reserved height and target inset cannot start descent before the real keyboard rises. */
    @Test
    fun editFlightWaitsForLiveImeWhenMenuHoldsKeyboardHeight() {
        val sendMotion = ComposerSendMotion()
        val editingId = mutableStateOf<String?>(null)
        val heldBottom = 220
        val liveBottom = mutableIntStateOf(0)
        val imeTarget = mutableIntStateOf(0)
        val observed = mutableListOf<ComposerEditFlightGeometry>()
        val (motion, layout) = mountEditHost(sendMotion, editingId, observed, heldBottom)
        val source = editSource(Rect(120f, 390f, 340f, 460f), layout)
        motion.imeMetricsProvider = {
            EditImeMetrics(liveBottom.intValue, imeTarget.intValue, navBottomPx = 0, heldImeBottomPx = heldBottom)
        }
        composeRule.publishEditMotionState {
            editingId.value = source.messageIdHex
            assertTrue(motion.start(source))
        }
        composeRule.mainClock.advanceTimeBy(64)
        assertTrue("The menu starts clearing while the keyboard is hidden", motion.chromeDismissProgress > 0f)
        assertEquals("The reserved height does not start descent", 0f, motion.handoffProgress, 0f)

        composeRule.publishEditMotionState { liveBottom.intValue = 40 }
        composeRule.mainClock.advanceTimeBy(32)
        assertEquals("The still-closing keyboard does not start descent", 0f, motion.handoffProgress, 0f)

        composeRule.publishEditMotionState {
            liveBottom.intValue = 0
            imeTarget.intValue = 340
        }
        composeRule.mainClock.advanceTimeBy(64)
        assertEquals("The target alone does not start descent", 0f, motion.handoffProgress, 0f)

        composeRule.publishEditMotionState { liveBottom.intValue = 40 }
        composeRule.mainClock.advanceTimeBy(64)
        motion.assertDescentInProgress()
        val targetTop =
            composeRule.runOnIdle {
                checkNotNull(sendMotion.sourceEditor?.screenBounds()).top - (imeTarget.intValue - heldBottom)
            }
        composeRule.onRoot().captureToImage()
        val firstLanding = observed.last()
        assertEquals("The landing follows the taller target", targetTop, firstLanding.textTarget.top, 0.5f)

        composeRule.publishEditMotionState { liveBottom.intValue = 280 }
        composeRule.mainClock.advanceTimeBy(32)
        composeRule.onRoot().captureToImage()
        val nextLanding = observed.last()
        val liveSurface = composeRule.runOnIdle { checkNotNull(sendMotion.sourceSurface?.screenBounds()) }
        val keyboardTop = liveSurface.bottom + heldBottom - liveBottom.intValue
        motion.assertVisiblePillMatches(nextLanding, liveSurface, keyboardTop)
        assertTrue("The flight continues as live height passes the hold", nextLanding.progress > firstLanding.progress)
        assertEquals("The landing stays put above the hold", targetTop, nextLanding.textTarget.top, 0.5f)

        composeRule.publishEditMotionState { imeTarget.intValue = 0 }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onRoot().captureToImage()
        motion.assertDescentInProgress()
        assertEquals("Back keeps the landing point steady", targetTop, observed.last().textTarget.top, 0.5f)
        motion.assertVisiblePillMatches(observed.last(), liveSurface, keyboardTop)

        composeRule.publishEditMotionState { liveBottom.intValue = 0 }
        composeRule.mainClock.advanceTimeBy(900)
        assertFalse("The interrupted restore hands text back to the editor", motion.hidesEditorText)
    }

    /** The controls and the moving shell must coincide even when Back changes the keyboard target. */
    private fun ComposerEditMotion.assertVisiblePillMatches(
        flight: ComposerEditFlightGeometry,
        live: Rect,
        keyboardTop: Float,
    ) {
        val transform = composeRule.runOnIdle { composerSurfaceTransform() }
        assertTrue("Expected a partially revealed composer at ${flight.progress}", transform.alpha > 0f)
        assertEquals("Pill center", flight.bounds.center.y, live.center.y + transform.translationY, 0.5f)
        assertTrue("Bubble overlaps the keyboard", flight.bounds.bottom <= keyboardTop + 0.5f)
    }

    /** Measures signed projection from the applied keyboard height and uses the actual anchor in tabletop. */
    @Test
    fun editFlightProjectsFromTheHeldComposerUntilTheLiveImeTakesOver() {
        val taller = EditImeMetrics(40, 340, navBottomPx = 24, heldImeBottomPx = 220)
        val livePastHold = taller.copy(imeBottomPx = 280)
        assertEquals(120f, taller.remainingLiftPx, 0f)
        assertEquals(120f, livePastHold.remainingLiftPx, 0f)
        assertEquals(60f, livePastHold.copy(heldImeBottomPx = 280).remainingLiftPx, 0f)
        assertEquals(60f, livePastHold.copy(heldImeBottomPx = null).remainingLiftPx, 0f)
        val snappedTaller = taller.copy(imeBottomPx = 340)
        assertFalse("A snapped keyboard can still be taller than the held composer", snappedTaller.alreadyDocked)
        assertTrue(snappedTaller.copy(heldImeBottomPx = null).alreadyDocked)

        val shorter = taller.copy(imeBottomPx = 160, imeTargetBottomPx = 160)
        assertEquals(-60f, shorter.remainingLiftPx, 0f)
        assertEquals(0f, taller.copy(usesImeProjection = false).remainingLiftPx, 0f)
        assertEquals(0f, shorter.copy(usesImeProjection = false).remainingLiftPx, 0f)
        assertFalse(shorter.alreadyDocked)
        assertTrue(shorter.copy(heldImeBottomPx = 160).alreadyDocked)
        assertEquals(
            -60f,
            EditFlightImeState(imeCoupled = true).effectiveLiftPx(shorter, maxSafeLiftPx = 320f),
            0f,
        )
    }

    /** The horizontal lead starts at the lead-in fraction on frame 0 and converges with the flight at 1. */
    @Test
    fun horizontalLeadConvergesWithFlight() {
        assertEquals(0f, editHorizontalProgress(0f, 0f), 0.0001f)
        assertEquals(EDIT_LEAD_IN_HORIZONTAL_FRACTION, editHorizontalProgress(0f, 1f), 0.0001f)
        assertEquals(1f, editHorizontalProgress(1f, 0f), 0.0001f)
        assertEquals(1f, editHorizontalProgress(1f, 1f), 0.0001f)
        var previous = 0f
        for (step in 0..10) {
            val p = step / 10f
            val h = editHorizontalProgress(p, 1f)
            assertTrue("Horizontal progress stays ahead of the flight and monotonic", h >= p && h >= previous)
            previous = h
        }
    }

    /** Mounts the motion host over a dark transcript with a bottom composer and an optional held keyboard inset. */
    private fun mountEditHost(
        sendMotion: ComposerSendMotion,
        editingId: MutableState<String?>,
        observed: MutableList<ComposerEditFlightGeometry>,
        heldBottom: Int = 0,
    ): Pair<ComposerEditMotion, TextLayoutResult> {
        var editMotion: ComposerEditMotion? = null
        var layout: TextLayoutResult? = null
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true, fontScale = 1f) {
                CompositionLocalProvider(
                    LocalSystemAnimationsEnabled provides true,
                    LocalComposerEditGeometryObserver provides { observed += it },
                ) {
                    ComposerMotionHost(sendMotion, editingId.value, true) {
                        editMotion = LocalComposerEditMotion.current
                        Box(Modifier.fillMaxSize().background(Color.Black)) {
                            Text(
                                text = "Edit me without waiting",
                                style = MaterialTheme.typography.bodyLarge.copy(color = Color.White),
                                onTextLayout = { layout = it },
                                modifier = Modifier.align(Alignment.TopEnd).padding(24.dp),
                            )
                            Box(
                                Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = heldBottom.dp)
                                    .fillMaxWidth()
                                    .height(72.dp)
                                    .onGloballyPositioned {
                                        sendMotion.sourceSurface = it
                                        sendMotion.sourceEditor = it
                                    },
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        return checkNotNull(editMotion) to checkNotNull(layout)
    }

    /** An LTR bubble at [frame] with a blue fill, as the long-press menu hands it to the edit flight. */
    private fun editSource(
        frame: Rect,
        layout: TextLayoutResult,
    ): ComposerEditSource =
        ComposerEditSource(
            messageIdHex = "ee".repeat(32),
            text = "Edit me without waiting",
            layout = layout,
            frameBoundsOnScreen = frame,
            textBoundsOnScreen = Rect(frame.left + 12f, frame.top + 8f, frame.right - 12f, frame.bottom - 8f),
            fill = Color(0xFF2B6CB0),
            contentColor = Color.White,
            borderColor = Color.Transparent,
            strokeWidthPx = 0f,
            cornerRadiusPx = 16f,
            paragraphDirection = ResolvedTextDirection.Ltr,
        )
}
