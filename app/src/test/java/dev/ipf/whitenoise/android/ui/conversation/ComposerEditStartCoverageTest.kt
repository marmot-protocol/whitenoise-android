package dev.ipf.whitenoise.android.ui.conversation

import android.view.View
import androidx.compose.animation.core.AnimationState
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
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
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
 * Tapping Edit starts both axes and the menu fade together as the keyboard starts returning.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerEditStartCoverageTest {
    @get:Rule val composeRule = createComposeRule()

    /** A direct flight without a popup does not have a keyboard or picture barrier. */
    @Test
    fun directFlightMovesBothAxesWithinThreeFrames() {
        val sendMotion = ComposerSendMotion()
        val editingId = mutableStateOf<String?>(null)
        val observed = mutableListOf<ComposerEditFlightGeometry>()
        val (motion, layout) = composeRule.mountEditHost(sendMotion, editingId, observed)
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
        val landing = checkNotNull(sendMotion.sourceSurface?.screenBounds()).top
        assertTrue("Vertical flight has already started", drawn.progress in 0.001f..0.48f)
        assertTrue("Both axes move together", drawn.bounds.top > frame.top && drawn.bounds.top < landing)
        assertTrue(
            "The bubble starts widening toward the composer within three frames, drew ${drawn.bounds}",
            abs(drawn.bounds.left - frame.left) > 1f,
        )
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
        composeRule.runOnIdle { lift.handoffStarted = true }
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

    /** The popup retains its picture through commit even after the controls have faded. */
    @Test
    fun editPopupWaitsForTheReplacementDrawBeforeGivingUpItsPicture() {
        val ime = mutableStateOf(EditImeMetrics(0, 0, 24, null))
        val popup = ComposerEditPopupFixture(composeRule) { ime.value }
        val commit = popup.tapEditAndHoldCommit()
        composeRule.mainClock.advanceTimeBy(224)
        popup.assertWaitingForCommit()
        assertEquals(1f, popup.motion.popupChromeAlpha(), 0f)
        val source = checkNotNull(popup.motion.lastRenderedGeometry).bounds
        composeRule.publishEditMotionState { commit.run() }
        composeRule.mainClock.advanceTimeBy(48)
        popup.assertPreviewRetired()
        val moving = checkNotNull(popup.motion.lastRenderedGeometry)
        assertEquals("No expansion without a destination", source, moving.bounds)
        assertTrue("Backdrop responds before the keyboard", moving.scrimAlpha < EDIT_HANDOFF_SCRIM_ALPHA)
        assertTrue(popup.motion.popupChromeAlpha() in 0f..<1f)
        var previous = popup.motion.handoffProgress
        composeRule.publishEditMotionState { ime.value = ime.value.copy(imeTargetBottomPx = 220) }
        repeat(4) {
            composeRule.mainClock.advanceTimeBy(32)
            val drawn = checkNotNull(popup.motion.lastRenderedGeometry)
            assertHorizontalEdges(source, popup.composerBounds(), drawn)
            val progress = popup.motion.handoffProgress
            assertTrue("Stalled after the keyboard target arrived at $previous", progress > previous)
            previous = progress
        }
        composeRule.mainClock.advanceTimeBy(48)
        assertEquals(1f, popup.motion.handoffProgress, 0f)
        composeRule.publishEditMotionState { ime.value = ime.value.copy(imeBottomPx = 220) }
        composeRule.mainClock.advanceTimeBy(64)
        popup.assertClosedOnce()
    }

    /** If the renderer never commits, the native editor takes over without a second flight. */
    @Test
    fun lostCommitRevealsTheEditorAndIgnoresALateCallback() {
        val popup = ComposerEditPopupFixture(composeRule)
        val commit = popup.tapEditAndHoldCommit()
        composeRule.mainClock.advanceTimeBy(224)
        popup.assertWaitingForCommit()
        composeRule.mainClock.advanceTimeBy(192)
        popup.assertClosedOnce()
        composeRule.publishEditMotionState { commit.run() }
        composeRule.mainClock.advanceTimeBy(160)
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
        composeRule.mainClock.advanceTimeBy(800)
        popup.assertClosedOnce()
    }

    /** The replacement uses the first submitted frame even when callback collection precedes child drawing. */
    @Test
    fun firstCommitWithBubbleReleasesPreviewButLayoutAloneDoesNot() {
        val frame = BubbleFrameHandoff()
        val view =
            object : View(ApplicationProvider.getApplicationContext()) {
                /** Use Android's frame commit collection without a hardware renderer. */
                override fun isHardwareAccelerated(): Boolean = true
            }
        frame.beforeDraw(view)
        view.takeEditFrameCommit().run()
        assertFalse(frame.isReleased)
        frame.beforeDraw(view)
        frame.beforeDraw(view)
        val commit = view.takeEditFrameCommit()
        frame.drawn(view)
        assertFalse(frame.isReleased)
        commit.run()
        assertTrue(frame.isReleased)
    }

    /** A popup can lose its IME visibility guard before the activity submits its replacement. */
    @Test
    fun previewRemainsDrawableUntilTheReplacementFrameCommits() =
        runBlocking {
            val lift = FocusedMessageLift(source = null, motionEnabled = true)
            lift.present()
            lift.handoffStarted = true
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
            assertFalse(frame.isReleased)
            view.takeEditFrameCommit().run()
            // The commit itself must release the picture, not the waiter's 250 ms fallback.
            assertTrue(frame.isReleased)
            waiting.join()
            assertTrue(lift.handedOff)
            assertTrue(lift.handoffStarted)
            assertTrue(focusedStackDrawable(stackVisible = false, lift = lift))
            assertTrue(lift.shouldSkipPreviewDraw(200f, 60f))
        }

    /** Clearing an edit before first draw must unblock the popup immediately. */
    @Test
    fun interruptedFlightRetiresOnlyItsOwnPreview() {
        val (motion, layout) = composeRule.mountEditHost(ComposerSendMotion(), mutableStateOf(null), mutableListOf())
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

    /** A withdrawn target during settlement must not cause the editor to fall away from the held dock. */
    @Test
    fun backDuringSettleKeepsThePinnedDockUntilTheLiveInsetCatchesUp() {
        val rising = EditImeMetrics(44, 220, 0, null)
        val ime = mutableStateOf(rising)
        val progress = AnimationState(0f)
        val state = EditFlightImeState(imeCoupled = true)
        var finished = false
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            LaunchedEffect(Unit) {
                runUnifiedEditFlight(progress, state) { ime.value }
                finished = true
            }
        }
        composeRule.mainClock.advanceTimeBy(240)
        assertEquals(1f, progress.value, 0f)
        composeRule.publishEditMotionState { ime.value = rising.copy(imeTargetBottomPx = 0) }
        composeRule.mainClock.advanceTimeBy(80)
        composeRule.runOnIdle {
            assertFalse(finished)
            assertEquals(176f, state.effectiveLiftPx(ime.value, 600f), 0f)
        }
        composeRule.publishEditMotionState { ime.value = rising.copy(imeBottomPx = 220) }
        composeRule.mainClock.advanceTimeBy(48)
        composeRule.runOnIdle {
            assertTrue(finished)
            assertEquals(0f, state.effectiveLiftPx(ime.value, 600f), 0f)
        }
    }

    /** A single inset update can replace the whole rising animation during the flight. */
    @Test
    fun coldKeyboardSnappingToDockKeepsTheBubbleAboveTheLiveEdge() {
        val ime = mutableStateOf(EditImeMetrics(0, 0, 0, null))
        val progress = AnimationState(0f)
        val state = EditFlightImeState(imeCoupled = true)
        val start = Rect(36f, 440f, 340f, 530f)
        val dock = Rect(8f, 314f, 352f, 410f)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            LaunchedEffect(Unit) { runUnifiedEditFlight(progress, state) { ime.value } }
        }
        composeRule.mainClock.advanceTimeBy(64)
        val resting = dock.translate(0f, 220f)
        assertTrue(progress.value in 0.001f..0.99f)
        assertEquals(progress.value, state.verticalProgress(start, dock, resting, progress.value), 0f)
        composeRule.publishEditMotionState { ime.value = EditImeMetrics(220, 220, 0, null) }
        composeRule.mainClock.advanceTimeBy(48)
        composeRule.runOnIdle {
            assertTrue(progress.value > 0f && progress.value < 1f)
            val vertical = state.verticalProgress(start, dock, dock, progress.value)
            assertEquals(dock.bottom, editFlightBounds(start, dock, 0.5f, vertical).bottom, 0.01f)
        }
        composeRule.mainClock.advanceTimeBy(500)
    }

    /** A missing keyboard leaves the bubble intact until it moves to the resting editor. */
    @Test
    fun missingKeyboardKeepsBubbleColorThenMovesOnceToTheRestingEditor() {
        val send = ComposerSendMotion()
        val editing = mutableStateOf<String?>(null)
        val frames = mutableListOf<ComposerEditFlightGeometry>()
        val (motion, layout) = composeRule.mountEditHost(send, editing, frames)
        val source = editSource(Rect(120f, 120f, 340f, 190f), layout)
        send.sourceFill = Color.DarkGray
        motion.imeMetricsProvider = { EditImeMetrics(0, 0, navBottomPx = 0, heldImeBottomPx = null) }
        composeRule.publishEditMotionState {
            editing.value = source.messageIdHex
            assertTrue(motion.start(source))
            checkNotNull(motion.flight).apply {
                fromPopup = true
                preview.release()
            }
        }
        composeRule.mainClock.advanceTimeBy(80)
        composeRule.onRoot().captureToImage()
        val start = source.frameBoundsOnScreen
        var lastChrome = 1f
        repeat(5) { sample ->
            if (sample > 0) {
                composeRule.mainClock.advanceTimeBy(112)
                composeRule.onRoot().captureToImage()
            }
            val frame = frames.last()
            assertEquals("No false start", start, frame.bounds)
            assertEquals("Bubble changed color before moving", source.fill, frame.fill)
            assertTrue("Controls keep fading", motion.popupChromeAlpha() in 0f..<lastChrome)
            assertEquals(0f, motion.composerSurfaceAlpha, 0f)
            lastChrome = motion.popupChromeAlpha()
        }
        composeRule.mainClock.advanceTimeBy(EDIT_COLD_DOCK_LIMIT_MILLIS - 528 + 80)
        composeRule.onRoot().captureToImage()
        val moving = frames.last()
        assertTrue(moving.bounds.top > start.top + 1f && moving.bounds.width > start.width + 1f)
        assertTrue("Bubble changes color while moving", moving.fill != source.fill)
        assertHorizontalEdges(start, checkNotNull(send.sourceSurface?.screenBounds()), moving)
        composeRule.mainClock.advanceTimeBy(400)
        assertFalse("The direct fallback must complete without a keyboard", motion.hidesEditorText)
    }

    /** Both axes move on the first frame with a known destination. */
    @Test
    fun coldKeyboardDoesNotDelayOrSplitTheFlight() {
        val send = ComposerSendMotion().apply { sourceFill = Color.DarkGray }
        val editing = mutableStateOf<String?>(null)
        val frames = mutableListOf<ComposerEditFlightGeometry>()
        val (motion, layout) = composeRule.mountEditHost(send, editing, frames)
        val source = editSource(Rect(120f, 120f, 340f, 190f), layout)
        val dock = mutableIntStateOf(0)
        motion.imeMetricsProvider = { EditImeMetrics(0, dock.intValue, 0, null) }
        composeRule.publishEditMotionState {
            editing.value = source.messageIdHex
            assertTrue(motion.start(source))
            checkNotNull(motion.flight).apply {
                fromPopup = true
                preview.release()
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(64)
        composeRule.onRoot().captureToImage()
        val start = source.frameBoundsOnScreen
        assertTrue("Bubble changed color while waiting", frames.all { it.fill == source.fill })
        val live = checkNotNull(send.sourceSurface?.screenBounds())
        assertEquals("No false start while dock can still land above bubble", start, frames.last().bounds)
        assertTrue("Respond before the keyboard", motion.handoffProgress > 0f)
        var previousTop = start.top
        var previousBottom = start.bottom
        composeRule.publishEditMotionState { dock.intValue = 220 }
        composeRule.mainClock.advanceTimeByFrame()
        val target = live.translate(0f, -220f)
        composeRule.onRoot().captureToImage()
        val first = frames.last()
        assertTrue("Move and resize together", first.bounds.width > start.width && first.bounds.top > start.top)
        assertTrue("Color follows the first movement", first.fill != source.fill)
        assertEquals(lerp(start.bottom, target.bottom, first.progress), first.bounds.bottom, 0.5f)
        var previous = first.progress
        repeat(4) {
            composeRule.mainClock.advanceTimeBy(32)
            composeRule.onRoot().captureToImage()
            val frame = frames.last()
            assertTrue("Flight stopped at $previous", frame.progress > previous)
            assertHorizontalEdges(start, target, frame)
            assertTrue("Retargeting stays bounded", frame.bounds.top in (previousTop - 0.5f)..(target.top + 0.5f))
            assertTrue("Bottom moves to dock", frame.bounds.bottom in (previousBottom - 0.5f)..(target.bottom + 0.5f))
            previous = frame.progress
            previousTop = frame.bounds.top
            previousBottom = frame.bounds.bottom
        }
        assertEquals(0f, motion.popupChromeAlpha(), 0.001f)
        composeRule.mainClock.advanceTimeBy(64)
        assertEquals("Complete within 224 ms", 1f, motion.handoffProgress, 0.001f)
        composeRule.mainClock.advanceTimeBy(700)
        assertFalse(motion.hidesEditorText)
    }

    /** A low bubble must never move up and back down while a floating keyboard opens. */
    @Test
    fun hiddenKeyboardThatOpensFloatingLandsOnTheActualEditorWithoutATail() {
        val send = ComposerSendMotion()
        val editing = mutableStateOf<String?>(null)
        val frames = mutableListOf<ComposerEditFlightGeometry>()
        val (motion, layout) = composeRule.mountEditHost(send, editing, frames)
        val restingTop = checkNotNull(send.sourceSurface?.screenBounds()).top
        val source = editSource(Rect(120f, restingTop - 78f, 340f, restingTop - 8f), layout)
        val ime = mutableStateOf(EditImeMetrics(0, 0, 0, null))
        motion.imeMetricsProvider = { ime.value }
        composeRule.publishEditMotionState {
            editing.value = source.messageIdHex
            assertTrue(motion.start(source))
            checkNotNull(motion.flight).apply {
                fromPopup = true
                preview.release()
            }
        }
        composeRule.mainClock.advanceTimeBy(48)
        composeRule.onRoot().captureToImage()
        val waited = frames.last().bounds
        assertEquals(source.frameBoundsOnScreen, waited)
        composeRule.publishEditMotionState { ime.value = ime.value.copy(imeVisible = true) }
        repeat(13) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.onRoot().captureToImage()
        }
        val destination = checkNotNull(send.sourceSurface?.screenBounds())
        assertFalse("No wait for a nonexistent dock", motion.hidesEditorText)
        assertTrue(frames.any { it.progress in 0.2f..0.8f })
        assertTrue(frames.zipWithNext().all { (a, b) -> b.bounds.top >= a.bounds.top - 0.5f })
        assertEquals(destination.top, frames.last().bounds.top, 1f)
        assertEquals(destination.top, frames.last().textTarget.top, 1f)
    }

    /** An unambiguously below-editor bubble glides upward during cold wake and stays strictly above a rising IME. */
    @Test
    fun coldKeyboardWakeAdvancesVerticalOffsetAndStaysAboveRisingIme() {
        composeRule.verifyColdWakeAdvancesAndClearsRisingIme()
    }

    /** A lower-half source with a slow docked editor still below it never moves upward during wake or landing. */
    @Test
    fun lowerHalfBubbleWithSlowDockedEditorBelowNeverReverses() {
        composeRule.verifyLowerHalfEditorBelowNeverReverses(dockedTargetPx = 140)
    }

    /** A lower-half source that times out to the resting editor never moves upward before descending. */
    @Test
    fun lowerHalfBubbleWithRestingEditorTimeoutNeverReverses() {
        composeRule.verifyLowerHalfEditorBelowNeverReverses(dockedTargetPx = null)
    }

    /** A tall docked keyboard (520 px on an 800 px canvas) landing above y=240 never reverses a cold wake. */
    @Test
    @Config(qualifiers = "en-w360dp-h800dp-mdpi")
    fun tallDockedKeyboardAboveBubbleNeverReversesColdEditFlight() {
        composeRule.verifyTallDockedKeyboardNeverReverses()
    }

    /** Move toward the reserved space on both axes, then adjust smoothly for a taller keyboard. */
    @Test
    fun heldDockStartsWithTheReturningKeyboardAndTracksItsTallerTarget() {
        val send = ComposerSendMotion()
        val editing = mutableStateOf<String?>(null)
        val target = mutableIntStateOf(0)
        val frames = mutableListOf<ComposerEditFlightGeometry>()
        val (motion, layout) = composeRule.mountEditHost(send, editing, frames, heldBottom = 220)
        val source = editSource(Rect(120f, 390f, 340f, 460f), layout)
        val live = mutableIntStateOf(0)
        motion.imeMetricsProvider = { EditImeMetrics(live.intValue, target.intValue, 0, 220) }
        composeRule.publishEditMotionState {
            editing.value = source.messageIdHex
            assertTrue(motion.start(source))
            checkNotNull(motion.flight).apply {
                fromPopup = true
                preview.release()
            }
        }
        composeRule.mainClock.advanceTimeBy(48)
        composeRule.onRoot().captureToImage()
        val departure = frames.last()
        val start = source.frameBoundsOnScreen
        assertTrue("Widen while the held keyboard wakes", departure.bounds.width > start.width + 1f)
        val surface = checkNotNull(send.sourceSurface?.screenBounds())
        assertEquals(editFlightBounds(start, surface, departure.progress, departure.progress), departure.bounds)
        assertTrue(motion.popupChromeAlpha() in 0f..<1f)
        val held = checkNotNull(send.sourceEditor?.screenBounds()).top
        assertEquals(held, frames.last().textTarget.top, 0.5f)
        composeRule.publishEditMotionState { target.intValue = 340 }
        composeRule.mainClock.advanceTimeBy(48)
        composeRule.onRoot().captureToImage()
        motion.assertDescentInProgress()
        val lift = frames.last().liftPx
        assertTrue("The taller dock should ease in", lift > 0f && lift < 120f)
        assertEquals(held - lift, frames.last().textTarget.top, 0.5f)
        val p = frames.last().progress
        assertTrue("Keep moving from the last width", p > departure.progress && p < 1f)
        assertEquals(editFlightBounds(start, surface.translate(0f, -lift), p, p), frames.last().bounds)
        composeRule.publishEditMotionState { live.intValue = 310 }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onRoot().captureToImage()
        assertTrue("Rising keyboard must clear the bubble", frames.last().bounds.bottom <= surface.bottom - 90f + 0.5f)
        composeRule.mainClock.advanceTimeBy(80)
        composeRule.onRoot().captureToImage()
        assertEquals(held - 120f, frames.last().textTarget.top, 0.5f)
        composeRule.publishEditMotionState {
            live.intValue = 300
            target.intValue = 0
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onRoot().captureToImage()
        assertEquals("Back keeps the landing point steady", held - 120f, frames.last().textTarget.top, 0.5f)
        motion.assertVisiblePillMatches(frames.last(), surface, surface.bottom + 220 - 300)
        composeRule.publishEditMotionState { live.intValue = 0 }
        composeRule.mainClock.advanceTimeBy(900)
        assertFalse("An interrupted restore hands text back to the editor", motion.hidesEditorText)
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
            "A shorter keyboard returns via the menu backdrop, never a downward projection",
            0f,
            EditFlightImeState(imeCoupled = true).effectiveLiftPx(shorter, maxSafeLiftPx = 320f),
            0f,
        )
    }

    /** A hidden IME adds no lift until the menu or Android supplies a dock. */
    @Test
    fun initialDockRespectsTheMeasuredWindow() {
        val cold = EditImeMetrics(0, 0, 24, null)
        assertEquals(24, cold.initialDockPx)
        assertEquals(220, cold.copy(heldImeBottomPx = 220).initialDockPx)
        assertEquals(280, cold.copy(imeTargetBottomPx = 280, heldImeBottomPx = 220).initialDockPx)
        assertEquals(24, cold.copy(usesImeProjection = false).initialDockPx)
    }
}

/**
 * Exercises unambiguous upward cold-wake glide for a bubble below the resting editor, keeping
 * width, height, color, and live rising-IME clearance steady.
 */
private fun ComposeContentTestRule.verifyColdWakeAdvancesAndClearsRisingIme() {
    val send = ComposerSendMotion().apply { sourceFill = Color.DarkGray }
    val editing = mutableStateOf<String?>(null)
    val frames = mutableListOf<ComposerEditFlightGeometry>()
    val (motion, layout) = mountEditHost(send, editing, frames)
    val resting = checkNotNull(send.sourceSurface?.screenBounds())
    val start = Rect(120f, resting.top + 8f, 340f, resting.bottom + 14f)
    val source = editSource(start, layout)
    val ime = mutableStateOf(EditImeMetrics(0, 0, navBottomPx = 0, heldImeBottomPx = null))
    motion.imeMetricsProvider = { ime.value }
    publishEditMotionState {
        editing.value = source.messageIdHex
        assertTrue(motion.start(source))
        checkNotNull(motion.flight).apply {
            fromPopup = true
            preview.release()
        }
    }
    mainClock.advanceTimeByFrame()
    runOnIdle { motion.surfaceAnchor = send.sourceSurface }
    var lastTop = start.top
    repeat(4) {
        mainClock.advanceTimeBy(64)
        onRoot().captureToImage()
        val frame = frames.last()
        assertFalse("Keyboard still cold", frame.ime.imeStartedRising)
        assertTrue("Vertical offset advances upward during cold wake", frame.bounds.top < lastTop)
        assertWakeSizeSteady(start, frame.bounds)
        assertEquals("Color stays steady during cold wake", source.fill, frame.fill)
        lastTop = frame.bounds.top
    }
    publishEditMotionState { ime.value = EditImeMetrics(180, 220, 0, null) }
    mainClock.advanceTimeByFrame()
    onRoot().captureToImage()
    assertTrue(
        "Bubble stays strictly above rising keyboard edge",
        frames.last().bounds.bottom <= resting.bottom - 180f + 0.5f,
    )
    mainClock.advanceTimeBy(400)
    assertFalse(motion.hidesEditorText)
}

/**
 * Follows a bubble starting at y=240 on an 800 px canvas through a late 520 px tall docked keyboard
 * (above any 55% ceiling), verifying the bubble never drifts downward before ascending to land.
 */
private fun ComposeContentTestRule.verifyTallDockedKeyboardNeverReverses() {
    val send = ComposerSendMotion().apply { sourceFill = Color.DarkGray }
    val editing = mutableStateOf<String?>(null)
    val frames = mutableListOf<ComposerEditFlightGeometry>()
    val (motion, layout) = mountEditHost(send, editing, frames)
    val restingTop = checkNotNull(send.sourceSurface?.screenBounds()).top
    val start = Rect(120f, 240f, 340f, 310f)
    val source = editSource(start, layout)
    val ime = mutableStateOf(EditImeMetrics(0, 0, navBottomPx = 0, heldImeBottomPx = null))
    motion.imeMetricsProvider = { ime.value }
    publishEditMotionState {
        editing.value = source.messageIdHex
        assertTrue(motion.start(source))
        checkNotNull(motion.flight).apply {
            fromPopup = true
            preview.release()
        }
    }
    mainClock.advanceTimeByFrame()
    runOnIdle { motion.surfaceAnchor = send.sourceSurface }
    repeat(3) {
        mainClock.advanceTimeBy(64)
        onRoot().captureToImage()
        val wake = frames.last()
        assertEquals(
            "Bubble must defer downward wake while a tall dock can land above it",
            start.top,
            wake.bounds.top,
            0.01f,
        )
        assertWakeSizeSteady(start, wake.bounds)
        assertEquals("Color stays steady during cold wake", source.fill, wake.fill)
    }
    val tallDockPx = 520
    publishEditMotionState { ime.value = EditImeMetrics(0, tallDockPx, 0, null) }
    repeat(16) {
        mainClock.advanceTimeByFrame()
        onRoot().captureToImage()
    }
    publishEditMotionState { ime.value = EditImeMetrics(tallDockPx, tallDockPx, 0, null) }
    mainClock.advanceTimeBy(64)
    onRoot().captureToImage()
    val expectedTop = restingTop - tallDockPx.toFloat()
    assertTrue("Tall docked editor must land above start.top", expectedTop < start.top)
    assertTrue("Expected landing frames after wake", frames.any { it.progress in 0.2f..0.8f })
    assertTrue(
        "Bubble must never drift downward below its starting edge",
        frames.all { it.bounds.top <= start.top + 0.5f },
    )
    assertTrue(
        "Bubble must move monotonically upward from first wake frame through landing",
        frames.zipWithNext().all { (a, b) -> b.bounds.top <= a.bounds.top + 0.5f },
    )
    assertEquals(expectedTop, frames.last().bounds.top, 1f)
    assertFalse("Edit flight must finish cleanly", motion.hidesEditorText)
}

/**
 * Follows a lower-half source from its first cold-wake frame through landing with an editor below
 * it, verifying the bubble never reverses upward on either a slow docked keyboard or wait timeout.
 */
private fun ComposeContentTestRule.verifyLowerHalfEditorBelowNeverReverses(dockedTargetPx: Int?) {
    val send = ComposerSendMotion().apply { sourceFill = Color.DarkGray }
    val editing = mutableStateOf<String?>(null)
    val frames = mutableListOf<ComposerEditFlightGeometry>()
    val (motion, layout) = mountEditHost(send, editing, frames)
    val restingTop = checkNotNull(send.sourceSurface?.screenBounds()).top
    val start = Rect(120f, 360f, 340f, 430f)
    val source = editSource(start, layout)
    val ime = mutableStateOf(EditImeMetrics(0, 0, navBottomPx = 0, heldImeBottomPx = null))
    motion.imeMetricsProvider = { ime.value }
    publishEditMotionState {
        editing.value = source.messageIdHex
        assertTrue(motion.start(source))
        checkNotNull(motion.flight).apply {
            fromPopup = true
            preview.release()
        }
    }
    mainClock.advanceTimeByFrame()
    runOnIdle { motion.surfaceAnchor = send.sourceSurface }
    repeat(3) {
        mainClock.advanceTimeBy(64)
        onRoot().captureToImage()
        val wake = frames.last()
        assertEquals("Ambiguous lower-half source must not move upward during wake", start.top, wake.bounds.top, 0.01f)
        assertWakeSizeSteady(start, wake.bounds)
        assertEquals("Color stays steady during cold wake", source.fill, wake.fill)
    }
    if (dockedTargetPx != null) {
        publishEditMotionState { ime.value = EditImeMetrics(0, dockedTargetPx, 0, null) }
    } else {
        repeat(8) {
            mainClock.advanceTimeBy(64)
            onRoot().captureToImage()
        }
    }
    repeat(16) {
        mainClock.advanceTimeByFrame()
        onRoot().captureToImage()
    }
    if (dockedTargetPx != null) {
        publishEditMotionState { ime.value = EditImeMetrics(dockedTargetPx, dockedTargetPx, 0, null) }
        mainClock.advanceTimeBy(64)
        onRoot().captureToImage()
    }
    val expectedTop = restingTop - (dockedTargetPx ?: 0).toFloat()
    assertTrue("Expected landing frames after wake", frames.any { it.progress in 0.2f..0.8f })
    assertTrue("Bubble must never rise above its starting edge", frames.all { it.bounds.top >= start.top - 0.5f })
    assertTrue(
        "Bubble must move monotonically downward from first wake frame through landing",
        frames.zipWithNext().all { (a, b) -> b.bounds.top >= a.bounds.top - 0.5f },
    )
    assertEquals(expectedTop, frames.last().bounds.top, 1f)
    assertFalse("Edit flight must finish cleanly", motion.hidesEditorText)
}

/** Cold wake drifts vertically without changing bubble width or height before the destination arrives. */
private fun assertWakeSizeSteady(
    source: Rect,
    current: Rect,
) {
    assertEquals("Width must stay steady during wake", source.width, current.width, 0.01f)
    assertEquals("Height must stay steady during wake", source.height, current.height, 0.01f)
}

/** Each edge travels independently toward its measured destination at the same progress. */
private fun assertHorizontalEdges(
    source: Rect,
    target: Rect,
    frame: ComposerEditFlightGeometry,
) {
    assertEquals("Left edge", lerp(source.left, target.left, frame.progress), frame.bounds.left, 0.5f)
    assertEquals("Right edge", lerp(source.right, target.right, frame.progress), frame.bounds.right, 0.5f)
}

/** Mounts the motion host over a dark transcript with a bottom composer and an optional held keyboard inset. */
private fun ComposeContentTestRule.mountEditHost(
    sendMotion: ComposerSendMotion,
    editingId: MutableState<String?>,
    observed: MutableList<ComposerEditFlightGeometry>,
    heldBottom: Int = 0,
): Pair<ComposerEditMotion, TextLayoutResult> {
    var editMotion: ComposerEditMotion? = null
    var layout: TextLayoutResult? = null
    mainClock.autoAdvance = false
    setContent {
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
    waitForIdle()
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
