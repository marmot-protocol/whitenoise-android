package dev.ipf.whitenoise.android.ui.conversation.messages

import org.junit.Assert.assertEquals
import org.junit.Test

/** Forward destination rows connect only within their pinned or unpinned run, never across the pinned divider. */
class ForwardTargetSegmentTest {
    /** Without a pinned boundary every destination belongs to one run. */
    @Test
    fun withoutABoundaryTheWholeListIsOneRun() {
        assertEquals(
            listOf(ForwardTargetSegment(0, 3), ForwardTargetSegment(1, 3), ForwardTargetSegment(2, 3)),
            (0 until 3).map { forwardTargetSegment(it, size = 3, pinnedBoundary = null) },
        )
    }

    /** The pinned run ends at the boundary and the unpinned run restarts at index zero after it. */
    @Test
    fun theBoundarySplitsPinnedAndUnpinnedRuns() {
        assertEquals(
            listOf(
                ForwardTargetSegment(0, 2),
                ForwardTargetSegment(1, 2),
                ForwardTargetSegment(0, 3),
                ForwardTargetSegment(1, 3),
                ForwardTargetSegment(2, 3),
            ),
            (0 until 5).map { forwardTargetSegment(it, size = 5, pinnedBoundary = 2) },
        )
    }
}
