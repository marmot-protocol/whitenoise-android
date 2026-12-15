package dev.ipf.whitenoise.android.ui.conversation

import android.view.View
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.messages.FocusedMessageBackdropLease
import dev.ipf.whitenoise.android.ui.conversation.messages.FocusedMessageLift
import dev.ipf.whitenoise.android.ui.conversation.messages.focusedMessageScrim
import dev.ipf.whitenoise.android.ui.conversation.messages.focusedStackDrawable
import dev.ipf.whitenoise.android.ui.conversation.messages.popupChromeAlpha
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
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
        val alpha = motion.popupChromeAlpha()
        assertTrue("Menu still visible and fading within three frames, alpha $alpha", alpha > 0f && alpha < 1f)
        assertTrue("Scrim softens within three frames", drawn.scrimAlpha < EDIT_HANDOFF_SCRIM_ALPHA)
    }

    /** A second dark layer changes the white transcript from 12% brightness to about 1%. */
    @Test
    fun pendingMenuDimsConversationOnlyOnceAndReleasesItsBackdrop() {
        val lift = FocusedMessageLift(source = null, motionEnabled = true)
        val send = ComposerSendMotion()
        val presence = mutableStateOf(1f)
        val mounted = mutableStateOf(true)
        lift.present()
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true, fontScale = 1f) {
                ComposerMotionHost(send, null, true) {
                    Box(Modifier.fillMaxSize().background(Color.White))
                    if (mounted.value) {
                        FocusedMessageBackdropLease(lift, presence)
                        Box(Modifier.fillMaxSize().then(focusedMessageScrim(lift)))
                    }
                }
            }
        }

        /** Samples the white transcript beneath the scrim to detect a second dim layer. */
        fun brightness() =
            composeRule
                .onRoot()
                .captureToImage()
                .toPixelMap()[8, 8]
                .red
        assertEquals(1f - EDIT_HANDOFF_SCRIM_ALPHA, brightness(), 0.02f)
        composeRule.runOnIdle { lift.handoffPending = true }
        assertEquals(1f - EDIT_HANDOFF_SCRIM_ALPHA, brightness(), 0.02f)
        composeRule.runOnIdle { presence.value = 0.5f }
        assertEquals(1f - EDIT_HANDOFF_SCRIM_ALPHA * 0.5f, brightness(), 0.02f)
        composeRule.runOnIdle { mounted.value = false }
        assertEquals(1f, brightness(), 0.02f)
    }

    /** Checks that a missing frame callback can delay the menu entrance only briefly. */
    @Test
    fun hardwareMenuStartsWhenTheWindowSkipsItsFirstCommitCallback() {
        val lift = FocusedMessageLift(source = null, motionEnabled = true)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            LaunchedEffect(lift) {
                lift.present()
                lift.startMotionAfterFirstDraw(hardware = true)
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.runOnIdle {
            assertTrue(lift.ready)
            assertFalse(lift.motionStarted)
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.runOnIdle {
            assertFalse(lift.firstFrame.isReleased)
            assertTrue(lift.motionStarted)
        }
    }

    /** A real Edit tap keeps the picture until the host commits, then fades the controls in their popup. */
    @Test
    fun editPopupWaitsForTheReplacementDrawBeforeGivingUpItsPicture() {
        val popup = ComposerEditPopupFixture(composeRule)
        val commit = popup.tapEditAndHoldCommit()
        popup.assertWaitingForCommit()

        composeRule.publishEditMotionState { commit.run() }
        composeRule.mainClock.advanceTimeBy(32)
        popup.assertPreviewRetired()
        composeRule.mainClock.advanceTimeBy(400)
        popup.assertClosedOnce()
    }

    /** Typing while the host commit is pending must immediately release the menu and reveal the editor. */
    @Test
    fun draftInputRetiresTheWaitingPopupEvenIfItsFrameCommitsLate() {
        val popup = ComposerEditPopupFixture(composeRule)
        val commit = popup.tapEditAndHoldCommit()
        popup.assertWaitingForCommit()

        composeRule.publishEditMotionState { popup.motion.onUserDraftChanged() }
        composeRule.mainClock.advanceTimeBy(48)
        popup.assertClosedOnce()
        composeRule.publishEditMotionState { commit.run() }
        composeRule.mainClock.advanceTimeBy(400)
        popup.assertClosedOnce()
    }

    /** A popup can lose its IME visibility guard before the activity submits its replacement. */
    @Test
    fun previewRemainsDrawableUntilTheReplacementFrameCommits() =
        runBlocking {
            val lift = FocusedMessageLift(source = null, motionEnabled = true)
            lift.present()
            lift.handoffPending = true
            val frame = BubbleFrameHandoff()
            val view =
                object : View(ApplicationProvider.getApplicationContext()) {
                    /** Forces the commit callback path so the test controls when the preview can disappear. */
                    override fun isHardwareAccelerated(): Boolean = true
                }
            val waiting =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    frame.awaitRelease()
                    lift.handoffToOverlay()
                }
            assertTrue(focusedStackDrawable(stackVisible = false, lift = lift))
            assertFalse(lift.shouldSkipPreviewDraw(200f, 60f))
            frame.drawn(view)
            frame.drawn(view)
            yield()
            assertFalse(lift.handedOff)
            view.takeEditFrameCommit().run()
            waiting.join()
            assertTrue(lift.handedOff)
            assertTrue(lift.shouldSkipPreviewDraw(200f, 60f))
        }

    /** Clearing an edit before first draw must unblock the popup immediately. */
    @Test
    fun interruptedFlightRetiresOnlyItsOwnPreview() {
        val (motion, layout) = mountEditHost(ComposerSendMotion(), mutableStateOf(null), mutableListOf())
        val source = editSource(Rect(120f, 120f, 340f, 190f), layout)
        composeRule.runOnIdle {
            assertTrue(motion.start(source))
            val old = checkNotNull(motion.flight)
            motion.onUserDraftChanged()
            assertTrue(old.preview.isReleased)
            assertTrue(motion.start(source))
            old.preview.release()
            assertFalse(checkNotNull(motion.flight).preview.isReleased)
            motion.clear()
        }
    }

    /** A rising keyboard may move farther in a single frame than the flight clock. */
    @Test
    fun coldKeyboardCannotOvertakeAnUpwardGlide() {
        val wake = EditImeMetrics(0, 220, 0, null)
        assertTrue(wake.canProjectFlight)
        assertFalse(wake.copy(heldImeBottomPx = 220).canProjectFlight)
        val state = EditFlightImeState(imeCoupled = true)
        state.pinDockTarget(wake)
        val start = Rect(36f, 440f, 340f, 530f)
        val target = Rect(8f, 314f, 352f, 410f)
        var previous = 0f
        for (inset in listOf(0, 44, 120, 194, 220, 220)) {
            val live = target.translate(0f, (220 - inset).toFloat())
            val fraction = state.verticalProgress(start, target, live, 0.1f)
            assertTrue(fraction >= previous)
            assertTrue(editFlightBounds(start, target, 0.5f, fraction).bottom <= live.bottom + 0.01f)
            previous = fraction
        }
        assertEquals(1f, previous, 0f)
    }

    /** Checks that clearing the keyboard target on Back preserves the projected landing until the inset moves. */
    @Test
    fun backDuringColdRiseDoesNotMoveTheDestinationBeforeTheKeyboardMoves() {
        val state = EditFlightImeState(imeCoupled = true)
        val rising = EditImeMetrics(44, 220, 0, null)
        state.pinDockTarget(rising)
        val back = rising.copy(imeTargetBottomPx = 0)
        val lift = state.effectiveLiftPx(rising, 600f)
        assertEquals(176f, lift, 0f)
        assertEquals(lift, state.effectiveLiftPx(back, 600f), 0f)
        assertFalse(state.isProjectionAligned(back))
        assertEquals(220f, state.effectiveLiftPx(back.copy(imeBottomPx = 0), 600f), 0f)
        state.lockAligned()
        assertEquals(0f, state.effectiveLiftPx(back, 600f), 0f)
    }

    /** A single inset update can replace the whole rising animation after the cold wait. */
    @Test
    fun coldKeyboardSnappingToDockKeepsTheBubbleAboveTheLiveEdge() {
        val ime = mutableStateOf(EditImeMetrics(0, 0, 0, null))
        val progress = Animatable(0f)
        val state = EditFlightImeState(imeCoupled = true)
        val start = Rect(36f, 440f, 340f, 530f)
        val dock = Rect(8f, 314f, 352f, 410f)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            LaunchedEffect(Unit) { runUnifiedEditFlight(progress, Animatable(0f), state) { ime.value } }
        }
        composeRule.mainClock.advanceTimeBy(64)
        assertEquals(0f, state.verticalProgress(start, dock, dock, progress.value), 0f)
        composeRule.publishEditMotionState { ime.value = EditImeMetrics(220, 220, 0, null) }
        composeRule.mainClock.advanceTimeBy(48)
        composeRule.runOnIdle {
            assertTrue(progress.value > 0f && progress.value < 1f)
            val vertical = state.verticalProgress(start, dock, dock, progress.value)
            assertEquals(dock.bottom, editFlightBounds(start, dock, 0.5f, vertical).bottom, 0.01f)
        }
        composeRule.mainClock.advanceTimeBy(500)
    }

    /** Even if the keyboard stays cold, the bubble keeps widening after the menu has cleared. */
    @Test
    fun coldKeyboardWaitDoesNotFreezeTheBubbleAfterChromeDismissal() {
        val editingId = mutableStateOf<String?>(null)
        val observed = mutableListOf<ComposerEditFlightGeometry>()
        val (motion, layout) = mountEditHost(ComposerSendMotion(), editingId, observed)
        val source = editSource(Rect(120f, 120f, 340f, 190f), layout)
        motion.imeMetricsProvider = { EditImeMetrics(0, 0, 0, null) }
        composeRule.publishEditMotionState {
            editingId.value = source.messageIdHex
            assertTrue(motion.start(source))
        }
        composeRule.mainClock.advanceTimeBy(240)
        assertEquals("Rail clears while the keyboard is waking", 0f, motion.popupChromeAlpha(), 0.001f)
        var width = source.frameBoundsOnScreen.width
        repeat(5) {
            composeRule.mainClock.advanceTimeBy(80)
            composeRule.onRoot().captureToImage()
            val frame = observed.last()
            assertTrue("Bubble stopped widening at $width", frame.bounds.width > width)
            assertEquals(source.frameBoundsOnScreen.top, frame.bounds.top, 0.5f)
            width = frame.bounds.width
        }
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
        val source = editSource(Rect(120f, 120f, 340f, 190f), layout)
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
        assertTrue("The flight continues as live height passes the hold", nextLanding.progress > firstLanding.progress)
        assertEquals(
            "The landing stays put as live height passes the hold",
            targetTop,
            nextLanding.textTarget.top,
            0.5f,
        )

        composeRule.publishEditMotionState { imeTarget.intValue = 0 }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onRoot().captureToImage()
        motion.assertDescentInProgress()
        assertEquals("Back keeps the landing point steady", targetTop, observed.last().textTarget.top, 0.5f)

        composeRule.publishEditMotionState { liveBottom.intValue = 0 }
        composeRule.mainClock.advanceTimeBy(900)
        assertFalse("The interrupted restore hands text back to the editor", motion.hidesEditorText)
    }

    /** Measures signed projection from the applied keyboard height and uses the actual anchor in tabletop. */
    @Test
    fun editFlightProjectsFromTheHeldComposerUntilTheLiveImeTakesOver() {
        val taller = EditImeMetrics(40, 340, navBottomPx = 24, heldImeBottomPx = 220)
        for (live in listOf(0, 12, 24, 220)) {
            assertEquals(120f, taller.copy(imeBottomPx = live).remainingLiftPx, 0f)
        }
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
            textBoundsOnScreen = Rect(132f, 128f, 328f, 182f),
            fill = Color(0xFF2B6CB0),
            contentColor = Color.White,
            borderColor = Color.Transparent,
            strokeWidthPx = 0f,
            cornerRadiusPx = 16f,
            paragraphDirection = ResolvedTextDirection.Ltr,
        )
}
