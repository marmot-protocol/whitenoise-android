package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.state.ConversationPagingTraceSection
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The scroll-driven decisions behind an older page: when to fetch, and which row to report as the window anchor. */
class ConversationPagingPrefetchTest {
    /** Repeated layout reads skip ordinary rows and walk a mixed publication only once. */
    @Test
    fun pagingRowCountsReuseTheCurrentTimelinePublication() {
        val pagingRows = ConversationPagingRows(MutableStateFlow(emptyMap()))
        val messages = List(200) { localTimelineMessage(timelineAppMessage(it.toString())) }
        val ordinary = CountingPagingTimeline(messages)
        val edit = localTimelineMessage(timelineAppMessage("edit").copy(kind = 1009uL))
        val mixed = CountingPagingTimeline(listOf(edit) + messages.drop(1))

        repeat(120) {
            assertEquals(200, pagingRows.read(ordinary, false, null, "group").renderedSize)
        }
        assertEquals(0, ordinary.rowsRead)
        repeat(120) {
            assertEquals(199, pagingRows.read(mixed, true, null, "group").renderedSize)
        }
        assertEquals(200, mixed.rowsRead)
    }

    /** The page behind the oldest row is fetched only once the reader is within the prefetch margin. */
    @Test
    fun prefetchArmsOnlyWithinTheMargin() {
        assertTrue(prefetch(oldestVisibleIndex = OLDEST_ROW - OLDER_PAGE_PREFETCH_ROWS))
        assertTrue(prefetch(oldestVisibleIndex = OLDEST_ROW))
        assertFalse(prefetch(oldestVisibleIndex = OLDEST_ROW - OLDER_PAGE_PREFETCH_ROWS - 1))
    }

    /** Only a positive runway counts as invisible paging; an edge already on screen was seen. */
    @Test
    fun landingEventSplitsOnWhetherTheEdgeWasVisible() {
        assertEquals(ConversationPagingTraceSection.RUNWAY_KEPT, pageLandingEvent(runwayRows = 1))
        assertEquals(ConversationPagingTraceSection.EDGE_REACHED, pageLandingEvent(runwayRows = 0))
        assertEquals(ConversationPagingTraceSection.EDGE_REACHED, pageLandingEvent(runwayRows = -5))
    }

    /** A stop on the edge with more history is counted once, on entry, not on every layout pass. */
    @Test
    fun edgeStopIsCountedOncePerStop() {
        val tracker = PagingEdgeStopTracker()
        assertFalse(tracker.observe(OLDEST_ROW, OLDEST_ROW, hasMoreBefore = true, scrolling = true))
        assertTrue(tracker.observe(OLDEST_ROW, OLDEST_ROW, hasMoreBefore = true, scrolling = false))
        assertFalse(tracker.observe(OLDEST_ROW, OLDEST_ROW, hasMoreBefore = true, scrolling = false))
        assertFalse(tracker.observe(OLDEST_ROW - 3, OLDEST_ROW, hasMoreBefore = true, scrolling = false))
        assertTrue(tracker.observe(OLDEST_ROW, OLDEST_ROW, hasMoreBefore = true, scrolling = false))
    }

    /** Resting on the true beginning of history, or with no rows on screen, is not a paging stop. */
    @Test
    fun edgeStopIgnoresExhaustedHistoryAndEmptyLayouts() {
        val tracker = PagingEdgeStopTracker()
        assertFalse(tracker.observe(OLDEST_ROW, OLDEST_ROW, hasMoreBefore = false, scrolling = false))
        assertFalse(tracker.observe(-1, OLDEST_ROW, hasMoreBefore = true, scrolling = false))
    }

    /** No fetch before an anchor, mid-page, at the end, or while an unanswered page leaves retry to the reader. */
    @Test
    fun prefetchRespectsTheLoadingExhaustedAndBlockedGuards() {
        assertFalse(prefetch(anchored = false))
        assertFalse(prefetch(hasMoreBefore = false))
        assertFalse(prefetch(pageInFlight = true))
        assertFalse(prefetch(oldestVisibleIndex = -1))
        assertFalse(prefetch(olderPageBlocked = true))
    }

    /** Return once the newest message shows; not for a live, incomplete, history, mid-page or unplaced window. */
    @Test
    fun aParkedWindowReturnsToTheLatestOnlyWhenEveryConditionHolds() {
        assertTrue(returnToLatest())
        assertFalse(returnToLatest(windowFollowsLatest = true))
        assertFalse(returnToLatest(hasMoreAfter = true))
        assertFalse(returnToLatest(newestMessageVisible = false))
        assertFalse(returnToLatest(pageInFlight = true))
        assertFalse(returnToLatest(anchored = false))
    }

    /** Park when the reader settles in history; not when parked, at the tail, mid-page or unplaced. */
    @Test
    fun aFollowingWindowParksOnlyWhenTheReaderSettlesInHistory() {
        assertTrue(park())
        assertFalse(park(windowFollowsLatest = false))
        assertFalse(park(newestMessageVisible = true))
        assertFalse(park(readingHistory = false))
        assertFalse(park(pageInFlight = true))
        assertFalse(park(anchored = false))
    }

    /** The park picks the newest visible row that maps to a retained message, skipping rows like day headers. */
    @Test
    fun theParkAnchorResolvesListKeysThroughTheirRows() {
        val retained = mapOf("local-send" to MESSAGE_ID, "msg:$OTHER_ID" to OTHER_ID)
        val confirmedSendFirst = listOf("day:today", "local-send", "msg:$OTHER_ID")
        assertEquals(MESSAGE_ID, newestVisibleRetainedMessageId(confirmedSendFirst, retained::get))
        val pendingFirst = listOf(null, "pending-local", "msg:$OTHER_ID")
        assertEquals(OTHER_ID, newestVisibleRetainedMessageId(pendingFirst, retained::get))
        assertNull(newestVisibleRetainedMessageId(listOf("day:today"), retained::get))
    }

    /** Only ids MDK issued may be reported, so MDK can place the page against the reader's row. */
    @Test
    fun onlyAuthoritativeMessageRowKeysYieldAnAnchorId() {
        assertEquals(MESSAGE_ID, conversationAnchorMessageId("msg:$MESSAGE_ID"))
        assertNull(conversationAnchorMessageId("msg:0d2b6c1e-4f6a-4b1e-9c1d-3a7f0b2e5c88"))
        assertNull(conversationAnchorMessageId("older-header"))
        assertNull(conversationAnchorMessageId("msg:" + "zz".repeat(32)))
        assertNull(conversationAnchorMessageId(null))
        assertNull(conversationAnchorMessageId(7))
    }

    /** Anchor selection skips the loading, error and spacer rows at the oldest end of the reversed list. */
    @Test
    fun structuralRowsAtTheOldestEndNeverBecomeTheAnchor() {
        val visible =
            listOf(
                "msg:$MESSAGE_ID",
                "older-messages-loading",
                "conversation-load-error-top",
            )

        val chosen = visible.lastOrNull { conversationAnchorMessageId(it) != null }

        assertEquals("msg:$MESSAGE_ID", chosen)
        assertEquals(MESSAGE_ID, conversationAnchorMessageId(chosen))
    }

    /** Evaluates the predicate with one field varied from a prefetch-ready baseline. */
    private fun prefetch(
        anchored: Boolean = true,
        hasMoreBefore: Boolean = true,
        pageInFlight: Boolean = false,
        olderPageBlocked: Boolean = false,
        oldestVisibleIndex: Int = OLDEST_ROW,
    ) = shouldPrefetchOlder(
        anchored = anchored,
        hasMoreBefore = hasMoreBefore,
        pageInFlight = pageInFlight,
        olderPageBlocked = olderPageBlocked,
        oldestVisibleIndex = oldestVisibleIndex,
        oldestMessageListIndex = OLDEST_ROW,
    )

    /** Evaluates the return-to-latest predicate with one field varied from a ready baseline. */
    private fun returnToLatest(
        anchored: Boolean = true,
        hasMoreAfter: Boolean = false,
        pageInFlight: Boolean = false,
        windowFollowsLatest: Boolean = false,
        newestMessageVisible: Boolean = true,
    ) = shouldReturnToLatestWindow(
        anchored = anchored,
        hasMoreAfter = hasMoreAfter,
        pageInFlight = pageInFlight,
        windowFollowsLatest = windowFollowsLatest,
        newestMessageVisible = newestMessageVisible,
    )

    /** Evaluates the parking predicate with one field varied from a ready baseline. */
    private fun park(
        anchored: Boolean = true,
        pageInFlight: Boolean = false,
        windowFollowsLatest: Boolean = true,
        readingHistory: Boolean = true,
        newestMessageVisible: Boolean = false,
    ) = shouldParkFollowingWindow(
        anchored = anchored,
        pageInFlight = pageInFlight,
        windowFollowsLatest = windowFollowsLatest,
        readingHistory = readingHistory,
        newestMessageVisible = newestMessageVisible,
    )

    private companion object {
        const val OLDEST_ROW = 40
        val MESSAGE_ID = "ab".repeat(32)
        val OTHER_ID = "cd".repeat(32)
    }
}

/** An immutable test timeline that records how many rows a paging projection inspected. */
internal class CountingPagingTimeline(
    private val rows: List<TimelineMessage>,
) : AbstractList<TimelineMessage>() {
    var rowsRead = 0
        private set
    override val size: Int get() = rows.size

    /** Counts each inspected row. */
    override fun get(index: Int): TimelineMessage {
        rowsRead++
        return rows[index]
    }
}
