package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.animation.core.AnimationState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.junit4.v2.createComposeRule
import kotlinx.coroutines.runBlocking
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

/** Surface tone and backdrop respond while the keyboard supplies a destination for both axes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ComposerEditKeyboardStartTest {
    @get:Rule val rule = createComposeRule()
    private val metrics = mutableStateOf(EditImeMetrics(0, 0, 24, null))
    private val picture = BubbleFrameHandoff()
    private val progress = AnimationState(0f)
    private var started = false
    private lateinit var flight: EditFlightImeState

    /** Drive the two independent signals under the same test clock. */
    private fun start(coupled: Boolean = true) {
        flight = EditFlightImeState(coupled)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            LaunchedEffect(Unit) {
                picture.awaitEditStart(flight, progress) { metrics.value }
                started = true
            }
        }
        rule.mainClock.advanceTimeByFrame()
    }

    /** Do not complete a fast bubble flight ahead of a slow keyboard's first inset. */
    @Test
    fun firstPictureWaitsForTheDestinationButNotForTheRise() {
        picture.release()
        start()
        rule.mainClock.advanceTimeBy(48)
        assertFalse(started)
        assertTrue("Surface transition begins before the dock arrives", progress.value > 0f)
        assertEquals(0f, flight.travelProgress(progress.value), 0f)
        rule.publishEditMotionState { metrics.value = metrics.value.copy(imeTargetBottomPx = 248) }
        rule.mainClock.advanceTimeByFrame()
        assertTrue(started)
    }

    /** The replacement has already shown the starting geometry when the popup lets go. */
    @Test
    fun firstTickAfterCommitMovesWithoutSkippingAhead() {
        metrics.value = metrics.value.copy(heldImeBottomPx = 901)
        start()
        rule.mainClock.advanceTimeBy(96)
        assertEquals(0f, progress.value, 0f)
        picture.release()
        rule.mainClock.advanceTimeByFrame()
        val first = progress.value
        assertTrue("First movement after commit: $first", first > 0f && first <= 0.05f)
        rule.mainClock.advanceTimeByFrame()
        assertTrue(progress.value > first)
        rule.publishEditMotionState { metrics.value = metrics.value.copy(imeTargetBottomPx = 901) }
        rule.mainClock.advanceTimeByFrame()
        assertTrue(started)
    }

    /** A slow software keyboard must not start a flight toward the empty bottom edge. */
    @Test
    fun measuredDockAfterAnEarlyCommitStillStartsOneFlight() {
        picture.release()
        start()
        rule.mainClock.advanceTimeBy(208)
        assertFalse(started)
        assertTrue("The cold lead remains bounded while Android measures the dock", progress.value in 0.18f..0.35f)
        rule.publishEditMotionState { metrics.value = metrics.value.copy(imeTargetBottomPx = 840) }
        rule.mainClock.advanceTimeByFrame()
        assertTrue(started)
    }

    /** A cold dock announced after the initial timeout must not trigger a second landing. */
    @Test
    fun lateDockJoinsTheMovingPictureBeforeEditorReveal() {
        picture.release()
        start()
        rule.mainClock.advanceTimeBy(400)
        val appearanceAtTimeout = progress.value
        rule.mainClock.advanceTimeBy(192)
        assertFalse(started)
        assertTrue(progress.value > appearanceAtTimeout)
        assertEquals(0f, flight.travelProgress(progress.value), 0f)
        assertTrue(progress.value < EDIT_COMPOSER_REVEAL_START)
        rule.publishEditMotionState { metrics.value = metrics.value.copy(imeTargetBottomPx = 840) }
        rule.mainClock.advanceTimeByFrame()
        assertTrue(started)
    }

    /** No dock or platform commit may hold the editor indefinitely. Both deadlines run concurrently. */
    @Test
    fun missingKeyboardAndCommitShareOneDeadline() {
        start()
        rule.mainClock.advanceTimeBy(144)
        assertFalse(started)
        assertEquals("An uncommitted picture has no cold lead", 0f, progress.value, 0f)
        rule.mainClock.advanceTimeBy(EDIT_IME_START_BUDGET_MILLIS - 144 + 16)
        assertTrue(started)
        assertEquals("A lost commit cannot introduce a lead", 0f, progress.value, 0f)
    }

    /** Both axes start together at the reserved height and keep moving when a taller keyboard reports. */
    @Test
    fun heldDockWaitsForANewTargetAfterCommit() {
        metrics.value = metrics.value.copy(heldImeBottomPx = 838)
        start()
        assertFalse(started)
        picture.release()
        rule.mainClock.advanceTimeBy(96)
        assertFalse(started)
        assertTrue("Held progress after commit: ${progress.value}", progress.value in 0.1f..0.3f)
        val bubble = Rect(36f, 974f, 340f, 1268f)
        val editor = Rect(8f, 1136f, 352f, 1483f)
        val p = progress.value
        assertEquals(p, flight.verticalProgress(bubble, editor, editor, p, metrics.value), 0f)
        rule.publishEditMotionState { metrics.value = metrics.value.copy(imeTargetBottomPx = 901) }
        rule.mainClock.advanceTimeByFrame()
        assertTrue(started)
        flight.prepare(metrics.value)
        assertEquals(0f, flight.effectiveLiftPx(metrics.value, editor.top), 0f)
        assertEquals(p, flight.verticalProgress(bubble, editor, editor, p, metrics.value), 0f)
    }

    /** A delayed suggestion strip must not send the bubble past its destination and back. */
    @Test
    fun delayedTallerKeyboardKeepsTheBottomMovingTowardItsFinalPosition() {
        metrics.value = metrics.value.copy(heldImeBottomPx = 796)
        flight = EditFlightImeState(imeCoupled = true)
        rule.mainClock.autoAdvance = false
        picture.release()
        rule.setContent {
            LaunchedEffect(Unit) {
                picture.awaitEditStart(flight, progress) { metrics.value }
                runUnifiedEditFlight(progress, flight) { metrics.value }
            }
        }
        val bubble = Rect(36f, 974f, 340f, 1268f)
        val editor = Rect(8f, 1136f, 352f, 1483f)

        /** Sample the projected shell edge, including the keyboard's changing height. */
        fun bottom(): Float {
            val lift = flight.effectiveLiftPx(metrics.value, editor.top)
            val target = editor.translate(0f, -lift)
            val p = progress.value
            val vertical = flight.verticalProgress(bubble, target, editor, p, metrics.value)
            return editFlightBounds(bubble, target, p, vertical).bottom
        }
        rule.mainClock.advanceTimeBy(112)
        var previous = bottom()
        assertTrue(previous > bubble.bottom && previous < 1378f)
        rule.publishEditMotionState { metrics.value = metrics.value.copy(imeTargetBottomPx = 901) }
        repeat(8) {
            rule.mainClock.advanceTimeByFrame()
            val next = bottom()
            assertTrue("The bottom reversed or overshot: $previous to $next", next in previous - 0.01f..1378.01f)
            previous = next
        }
        assertEquals("Only the remaining distance needs animating", 1378f, previous, 0.01f)
        rule.mainClock.advanceTimeBy(EDIT_IME_SETTLE_TAIL_MILLIS + 160)
    }

    /** At the Pixel's observed 48 ms draw intervals no one step should consume half the trip. */
    @Test
    fun coldLandingSpreadsTravelAcrossLateResizeFrames() {
        val lead = 0.3f
        val moving = AnimationState(lead)
        val state = EditFlightImeState(imeCoupled = true).apply { landingStartProgress = lead }
        val dock = EditImeMetrics(0, 901, 63, null)
        val source = Rect(148f, 1603f, 1038f, 1897f)
        val target = Rect(42f, 1136f, 1038f, 1483f)
        val live = target.translate(0f, 838f)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            LaunchedEffect(Unit) { runUnifiedEditFlight(moving, state) { dock } }
        }
        val travel =
            List(13) {
                rule.mainClock.advanceTimeByFrame()
                state.verticalProgress(source, target, live, moving.value, dock)
            }
        assertEquals(1f, travel.last(), 0f)
        for (window in travel.windowed(4)) {
            val step = window.last() - window.first()
            assertTrue("Excessive travel in 48 ms: $window", step in 0f..0.42f)
        }
        rule.mainClock.advanceTimeBy(EDIT_IME_SETTLE_TAIL_MILLIS + 32)
    }

    /** A suggestion strip can reappear after Android reports the plain keyboard height. */
    @Test
    fun shorterTransientKeyboardNeverLowersTheHeldEditor() {
        val state = EditFlightImeState(imeCoupled = true)
        val held = EditImeMetrics(0, 0, 63, 838)
        state.prepare(held)
        val plain = held.copy(imeTargetBottomPx = 733)
        // The real handoff finishes measuring a shorter dock synchronously and drops the stale hold.
        runBlocking { state.measureDock(plain) }
        assertTrue(state.isProjectionAligned(plain))
        for (inset in listOf(0, 100, 320, 733, 838)) {
            val current = plain.copy(imeBottomPx = inset)
            assertEquals(0f, state.effectiveLiftPx(current, 1262f), 0f)
        }
        assertEquals(0f, state.effectiveLiftPx(plain.copy(heldImeBottomPx = 733, imeBottomPx = 733), 1367f), 0f)
    }

    /** A hidden keyboard can return floating after the popup has committed. */
    @Test
    @Config(qualifiers = "en-w360dp-h640dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun popupWithFloatingKeyboardNeverReversesOrWidensFirst() {
        val popup = ComposerEditPopupFixture(rule) { metrics.value }
        val commit = popup.tapEditAndHoldCommit()
        rule.mainClock.advanceTimeBy(128)
        val start = checkNotNull(popup.motion.lastRenderedGeometry).bounds
        rule.publishEditMotionState { commit.run() }
        rule.mainClock.advanceTimeBy(96)
        val end = popup.composerBounds()
        assertEquals(start, checkNotNull(popup.motion.lastRenderedGeometry).bounds)
        rule.publishEditMotionState { metrics.value = metrics.value.copy(imeVisible = true) }
        repeat(4) {
            rule.mainClock.advanceTimeByFrame()
            rule.waitForIdle()
            val frame = checkNotNull(popup.motion.lastRenderedGeometry)
            val bounds = editFlightBounds(start, end, frame.progress, frame.progress)
            assertEquals(bounds.left, frame.bounds.left, 0.5f)
            assertEquals(bounds.bottom, frame.bounds.bottom, 0.5f)
            assertEquals(0f, frame.liftPx, 0f)
        }
        rule.mainClock.advanceTimeBy(240)
        popup.assertClosedOnce()
    }

    /** A visible floating keyboard has no docked target. */
    @Test
    fun floatingKeyboardReleasesWithThePicture() {
        metrics.value = metrics.value.copy(imeVisible = true)
        picture.release()
        start()
        rule.mainClock.advanceTimeByFrame()
        assertTrue(started)
        assertEquals(0f, progress.value, 0f)
    }

    /** No soft keyboard request is expected from hardware input. */
    @Test
    fun physicalKeyboardUsesOnlyTheFrameCommit() {
        picture.release()
        start(coupled = false)
        rule.mainClock.advanceTimeByFrame()
        assertTrue(started)
        assertEquals(0f, progress.value, 0f)
    }

    /** A rising keyboard may move farther in a single frame than the flight clock. */
    @Test
    fun coldKeyboardCannotOvertakeAnUpwardGlide() {
        val wake = EditImeMetrics(0, 220, 0, null)
        assertEquals(220, wake.initialDockPx)
        assertEquals(220, wake.copy(heldImeBottomPx = 220).initialDockPx)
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

    /** A keyboard that settles at a different height lands the editor there without holding the old lift. */
    @Test
    fun unheldKeyboardRetargetMovesTheLandingWithoutAJump() {
        val rising = EditImeMetrics(120, 220, 0, null)
        metrics.value = rising
        val state = EditFlightImeState(imeCoupled = true)
        var finished = false
        rule.mainClock.autoAdvance = false
        rule.setContent {
            LaunchedEffect(Unit) {
                runUnifiedEditFlight(progress, state) { metrics.value }
                finished = true
            }
        }
        rule.mainClock.advanceTimeBy(240)
        assertEquals(1f, progress.value, 0f)
        assertEquals(100f, state.effectiveLiftPx(metrics.value, 600f), 0f)
        rule.publishEditMotionState { metrics.value = rising.copy(imeTargetBottomPx = 180) }
        rule.mainClock.advanceTimeByFrame()
        val first = state.effectiveLiftPx(metrics.value, 600f)
        assertTrue("The landing starts from the dock already shown, got $first", first in 90f..100f)
        rule.mainClock.advanceTimeBy(112)
        assertEquals(60f, state.effectiveLiftPx(metrics.value, 600f), 0f)
        rule.publishEditMotionState { metrics.value = rising.copy(imeBottomPx = 180, imeTargetBottomPx = 180) }
        rule.mainClock.advanceTimeBy(48)
        rule.runOnIdle {
            assertTrue("The editor settles with the keyboard instead of waiting out the tail", finished)
            assertEquals(0f, state.effectiveLiftPx(metrics.value, 600f), 0f)
        }
    }

    /** A hold can begin with the existing target. Ignore later target changes during that hold. */
    @Test
    fun repeatedTargetStillTransfersOwnershipToTheMenu() {
        metrics.value = EditImeMetrics(120, 220, 0, null)
        val state = EditFlightImeState(imeCoupled = true)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            LaunchedEffect(Unit) { runUnifiedEditFlight(progress, state) { metrics.value } }
        }
        rule.mainClock.advanceTimeBy(192)
        rule.publishEditMotionState { metrics.value = metrics.value.copy(heldImeBottomPx = 120) }
        rule.mainClock.advanceTimeByFrame()
        rule.publishEditMotionState { metrics.value = metrics.value.copy(imeTargetBottomPx = 300) }
        rule.mainClock.advanceTimeBy(112)
        assertEquals(100f, state.effectiveLiftPx(metrics.value, 600f), 0f)
        rule.mainClock.advanceTimeBy(600)
    }

    /** A second keyboard height mid-adjustment turns the landing around from where it is, not from the old target. */
    @Test
    fun secondRetargetStartsFromTheLandingOnScreen() {
        retargetTwice(liveInset = 120, firstDock = 180, secondDock = 200)
    }

    /** A live inset between the two docks floors the drawn landing, so the retarget must start from that floor. */
    @Test
    fun secondRetargetKeepsALandingHeldAtTheLiveInset() {
        retargetTwice(liveInset = 200, firstDock = 180, secondDock = 240)
    }

    /** A single update can lower the live edge while announcing a taller keyboard. */
    @Test
    fun fallingLiveInsetCannotLowerTheStartOfTheNextAdjustment() {
        retargetTwice(liveInset = 200, firstDock = 180, secondDock = 240, placed = 120, nextLive = 140)
    }

    /**
     * Docks the editor at 220 px over a keyboard at [liveInset], retargets to [firstDock], then to [secondDock]
     * halfway through that adjustment. The second adjustment starts at the drawn landing and settles on its dock.
     */
    private fun retargetTwice(
        liveInset: Int,
        firstDock: Int,
        secondDock: Int,
        placed: Int = liveInset,
        nextLive: Int = liveInset,
    ) {
        val rising = EditImeMetrics(liveInset, 220, 0, null)
        metrics.value = rising
        val state = EditFlightImeState(imeCoupled = true)
        state.updateComposerPlacement(rising.copy(imeBottomPx = placed))
        val lift = { state.effectiveLiftPx(metrics.value, 600f, recordDraw = true) }
        rule.mainClock.autoAdvance = false
        rule.setContent {
            LaunchedEffect(Unit) { runUnifiedEditFlight(progress, state) { metrics.value } }
        }
        rule.mainClock.advanceTimeBy(240)
        val docked = (220 - placed).toFloat()
        assertEquals(docked, lift(), 0f)
        rule.publishEditMotionState { metrics.value = rising.copy(imeTargetBottomPx = firstDock) }
        rule.mainClock.advanceTimeBy(48)
        val shown = lift()
        val firstLift = (maxOf(firstDock, liveInset) - placed).toFloat()
        assertTrue("The first adjustment is under way, got $shown", shown > minOf(docked, firstLift) + 1f)
        assertTrue("The first adjustment is under way, got $shown", shown < maxOf(docked, firstLift) - 1f)
        rule.publishEditMotionState {
            metrics.value = rising.copy(imeBottomPx = nextLive, imeTargetBottomPx = secondDock)
        }
        assertEquals("The second adjustment starts from the landing on screen", shown, rule.runOnIdle { lift() }, 0.01f)
        val settled = (secondDock - placed).toFloat()
        var distance = abs(settled - shown)
        repeat(8) {
            rule.mainClock.advanceTimeByFrame()
            val next = abs(settled - lift())
            assertTrue("The landing moved away from its new dock: $distance -> $next px", next <= distance + 0.01f)
            distance = next
        }
        assertEquals(settled, lift(), 0f)
    }

    /** A low bubble has a single destination even if a floating IME appears on the first or a later tick. */
    @Test
    fun unavailableKeyboardNeverProjectsThroughTheSource() {
        val bubble = Rect(36f, 560f, 340f, 630f)
        val editor = Rect(8f, 638f, 352f, 738f)
        for (visibleAt in listOf(0, 7, 100)) {
            val state = EditFlightImeState(imeCoupled = true)
            val metrics = EditImeMetrics(0, 0, 24, null, imeVisible = visibleAt == 0)
            state.prepare(metrics)
            for (step in 0..12) {
                val current = metrics.copy(imeVisible = step >= visibleAt)
                val p = step / 12f
                val target = editor.translate(0f, -state.effectiveLiftPx(current, editor.top))
                val vertical = state.verticalProgress(bubble, target, editor, p)
                assertEquals(560f + 78f * p, editFlightBounds(bubble, target, p, vertical).top, 0.001f)
                assertTrue(state.isProjectionAligned(current))
            }
        }
    }
}
