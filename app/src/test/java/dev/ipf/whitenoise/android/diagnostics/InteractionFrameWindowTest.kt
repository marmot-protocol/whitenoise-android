package dev.ipf.whitenoise.android.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InteractionFrameWindowTest {
    @Test
    fun usefulFrameMatchesTheMarkedVsyncAndCountsBlankFramesBetween() {
        val window = window(PerformanceInteraction.SEARCH_RESULTS)
        frames(window, count = 5)
        window.markUseful(vsync(3))

        val summary = requireNotNull(window.resolve(completion(4) + QUIET, QUIET, final = false))

        assertTrue(summary.complete)
        assertEquals(completion(0) - START, summary.firstFrameNanos)
        assertEquals(completion(3) - START, summary.usefulFrameNanos)
        assertEquals(2, summary.blankFrames)
        assertEquals(completion(4) - START, summary.settledNanos)
    }

    @Test
    fun usefulMarkIsMatchedByIntendedVsyncWhenTheFrameStartedLate() {
        val window = window(PerformanceInteraction.SEARCH_RESULTS)
        window.addFrame(vsync(0), vsync(0) + 3 * MS, 10 * MS, DEADLINE)

        window.markUseful(vsync(0))

        assertEquals(0, window.resolve(vsync(0) + 10 * MS + QUIET, QUIET, final = false)?.blankFrames)
    }

    @Test
    fun aMarkWithoutItsFrameStaysPendingAndAFinalResolveImputesNothing() {
        val window = window(PerformanceInteraction.SEARCH_RESULTS)
        frames(window, count = 2)
        window.markUseful(vsync(5))

        assertNull(window.resolve(completion(1) + QUIET, QUIET, final = false))
        val summary = requireNotNull(window.resolve(START + InteractionSession.CAP_NANOS, QUIET, final = true))

        assertFalse(summary.complete)
        assertEquals(completion(0) - START, summary.firstFrameNanos)
        assertNull(summary.usefulFrameNanos)
        assertNull(summary.blankFrames)
        assertNull(summary.settledNanos)
        assertEquals(completion(1) - START, summary.jankThroughNanos)
    }

    @Test
    fun previousFrameMarkResolvesToTheLastFramePresentedBeforeIt() {
        val window = window(PerformanceInteraction.ACCOUNT_SWITCH)
        frames(window, count = 2)
        window.markUseful(vsync(2) - 1L, exact = false)

        // Until a later frame or a quiet period, a frame at or before the mark may still be on its way.
        assertNull(window.resolve(completion(1), QUIET, final = false))
        window.addFrame(vsync(2), vsync(2), TOTAL, DEADLINE)

        val summary = window.resolve(completion(2) + QUIET, QUIET, final = false)
        assertEquals(completion(1) - START, summary?.usefulFrameNanos)
        assertEquals(0, summary?.blankFrames)
    }

    @Test
    fun jankCountsFramesOverDeadlineThroughSettledAndReportsTheLongest() {
        val window = window(PerformanceInteraction.CHAT_OPEN)
        window.addFrame(vsync(0), vsync(0), 30 * MS, DEADLINE)
        window.addFrame(vsync(2), vsync(2), 10 * MS, DEADLINE)
        window.addFrame(vsync(3), vsync(3), 20 * MS, DEADLINE)
        window.addFrame(vsync(5), vsync(5), 90 * MS, DEADLINE)
        window.markUseful(vsync(2))
        window.markSettled(vsync(3))

        val summary = requireNotNull(window.resolve(vsync(5), QUIET, final = false))

        assertTrue(summary.complete)
        assertEquals(2, summary.jankFrames)
        assertEquals(30 * MS, summary.longestFrameNanos)
        assertEquals(completion(3, 20 * MS) - START, summary.settledNanos)
    }

    @Test
    fun explicitSettleWaitsForItsHookAndNeverSettlesBeforeTheUsefulFrame() {
        val window = window(PerformanceInteraction.BACK_TO_LIST)
        frames(window, count = 4)
        window.markUseful(vsync(3))

        assertNull(window.resolve(completion(3) + QUIET, QUIET, final = false))
        window.markSettled(vsync(1))

        assertEquals(completion(3) - START, window.resolve(completion(3) + QUIET, QUIET, final = false)?.settledNanos)
    }

    @Test
    fun framesBeforeTheInputAreIgnoredAndOverflowEndsIncomplete() {
        val window = window(PerformanceInteraction.SEARCH_RESULTS, capacity = 2)
        window.addFrame(START - FRAME, START - FRAME, MS, DEADLINE)
        frames(window, count = 3)
        window.markUseful(vsync(1))

        val pending = window.resolve(completion(2) + QUIET, QUIET, final = false)
        val summary = requireNotNull(window.resolve(completion(2) + QUIET, QUIET, final = true))

        assertNull(pending)
        assertFalse(summary.complete)
        assertEquals(completion(0) - START, summary.firstFrameNanos)
        assertEquals(0, summary.blankFrames)
    }

    @Test
    fun aFlingReportsOnlySettledAndJank() {
        val window = window(PerformanceInteraction.CHAT_LIST_FLING)
        frames(window, count = 3)
        window.markSettled(vsync(2))

        val summary = requireNotNull(window.resolve(completion(2) + QUIET, QUIET, final = false))

        assertTrue(summary.complete)
        assertNull(summary.firstFrameNanos)
        assertNull(summary.usefulFrameNanos)
        assertNull(summary.blankFrames)
        assertEquals(completion(2) - START, summary.settledNanos)
    }

    @Test
    fun onlyTheFirstUsefulMarkCounts() {
        val window = window(PerformanceInteraction.TEXT_SEND_BUBBLE)

        assertTrue(window.markUseful(vsync(1)))
        assertFalse(window.markUseful(vsync(2)))
        assertFalse(window(PerformanceInteraction.TEXT_SEND_BUBBLE).markUseful(InteractionFrameWindow.NONE))
    }

    private fun window(
        kind: PerformanceInteraction,
        capacity: Int = InteractionFrameWindow.DEFAULT_CAPACITY,
    ) = InteractionFrameWindow(kind, START, START + 2 * MS, fromInput = true, capacity = capacity)

    private fun frames(
        window: InteractionFrameWindow,
        count: Int,
    ) = repeat(count) { window.addFrame(vsync(it), vsync(it), TOTAL, DEADLINE) }

    private fun vsync(index: Int): Long = START + MS + index * FRAME

    private fun completion(
        index: Int,
        total: Long = TOTAL,
    ): Long = vsync(index) + total

    private companion object {
        const val MS = 1_000_000L
        const val START = 1_000_000_000L
        const val FRAME = 16_666_667L
        const val TOTAL = 8 * MS
        const val DEADLINE = 16 * MS
        const val QUIET = InteractionSession.QUIET_NANOS
    }
}
