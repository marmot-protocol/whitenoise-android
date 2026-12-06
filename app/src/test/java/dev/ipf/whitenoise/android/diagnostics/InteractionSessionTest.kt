package dev.ipf.whitenoise.android.diagnostics

import android.view.View
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class InteractionSessionTest {
    private var now = START

    @Before
    fun startSession() {
        PerformanceDiagnostics.start()
        InteractionSession.nanoClock = { now }
    }

    @After
    fun stopSession() {
        InteractionSession.window?.let(InteractionSession::discard)
        InteractionSession.nanoClock = System::nanoTime
        PerformanceDiagnostics.stop()
    }

    /** An interaction that never settles stays open until two seconds, then reports what it saw as dropped. */
    @Test
    fun capEndsAnUnsettledInteractionAtTwoSeconds() {
        val window = InteractionFrameWindow(PerformanceInteraction.CHAT_OPEN, START, START, fromInput = true)
        InteractionSession.open(window)
        InteractionSession.onFrame(START + FRAME, START + FRAME, HALF_FRAME, FRAME)
        window.markUseful(START + FRAME)

        now = START + InteractionSession.CAP_NANOS - 1L
        tick()
        assertSame(window, InteractionSession.window)

        now = START + InteractionSession.CAP_NANOS
        tick()
        assertNull(InteractionSession.window)
        val lines = PerformanceDiagnostics.exportLines().filter { " interaction=chat_open " in it }
        assertTrue(lines.any { "phase=useful_frame" in it && "result=success" in it })
        assertTrue(lines.any { "phase=jank_summary" in it && "result=dropped" in it })
        assertTrue(lines.none { "phase=settled" in it })
    }

    /** The frame reporter feeds frames only while a window collects, and a closed window takes no more frames. */
    @Test
    fun collectingGateStopsFrameRecordingOnceTheWindowCloses() {
        assertFalse(InteractionPerformance.collecting)
        val window = InteractionFrameWindow(PerformanceInteraction.SEARCH_RESULTS, START, START, fromInput = false)
        InteractionSession.open(window)
        assertTrue(InteractionPerformance.collecting)
        InteractionSession.onFrame(START + FRAME, START + FRAME, HALF_FRAME, FRAME)

        InteractionSession.discard(window)
        assertFalse(InteractionPerformance.collecting)
        InteractionSession.onFrame(START + 2 * FRAME, START + 2 * FRAME, 4 * FRAME, FRAME)

        val summary = finalSummary(window)
        assertEquals(0, summary.jankFrames)
        assertEquals(HALF_FRAME, summary.longestFrameNanos)
    }

    /** A popup probe marks the frame at pre-draw, before the draw that collects frame commit callbacks, once. */
    @Test
    fun popupProbeMarksTheFrameAboutToDrawAndRemovesItself() {
        val window = InteractionFrameWindow(PerformanceInteraction.MESSAGE_MENU_OPEN, START, START, fromInput = false)
        val view = View(ApplicationProvider.getApplicationContext())
        var frame = START + FRAME
        var reads = 0
        val probe = PopupUsefulFrameProbe(window, view, frameNanos = { frame.also { reads += 1 } })
        view.viewTreeObserver.addOnPreDrawListener(probe)

        view.viewTreeObserver.dispatchOnPreDraw()
        frame += FRAME
        view.viewTreeObserver.dispatchOnPreDraw()
        window.addFrame(START + FRAME, START + FRAME, HALF_FRAME, FRAME)
        window.addFrame(START + 2 * FRAME, START + 2 * FRAME, HALF_FRAME, FRAME)

        val summary = finalSummary(window)
        assertEquals(FRAME + HALF_FRAME, summary.usefulFrameNanos)
        assertEquals(1, reads)
    }

    /** Search keystrokes join the open search interaction, so a typing burst is timed from its first keystroke. */
    @Test
    fun searchKeystrokesJoinTheOpenSearchInteraction() {
        InteractionPerformance.begin(PerformanceInteraction.SEARCH_RESULTS, fromInput = false)
        val burst = InteractionSession.window
        InteractionPerformance.begin(PerformanceInteraction.SEARCH_RESULTS, fromInput = false)
        assertSame(burst, InteractionSession.window)

        InteractionPerformance.begin(PerformanceInteraction.CHAT_OPEN)
        assertEquals(PerformanceInteraction.CHAT_OPEN, InteractionSession.window?.interaction)
    }

    private fun finalSummary(window: InteractionFrameWindow) =
        window.resolve(START + InteractionSession.CAP_NANOS, InteractionSession.QUIET_NANOS, final = true)!!

    // Robolectric runs a frame callback reposted during a frame in that same frame, so idling the main looper would
    // spin on the frame clock; the test runs the tick's evaluation directly instead.
    private fun tick() = InteractionSession.evaluate(final = false)

    private companion object {
        const val START = 10_000_000_000L
        const val FRAME = 16_000_000L
        const val HALF_FRAME = 8_000_000L
    }
}
