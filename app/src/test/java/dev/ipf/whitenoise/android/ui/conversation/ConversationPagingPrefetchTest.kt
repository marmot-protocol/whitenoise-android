package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.state.ConversationPagingTraceSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The scroll-driven decisions behind an older page: when to fetch, and which row to report as the
 * window anchor. Both are pure so they can be pinned without a composition.
 */
class ConversationPagingPrefetchTest {
    /** The page behind the oldest row is fetched once the reader is within the prefetch margin. */
    @Test
    fun prefetchArmsWithinTheMargin() {
        assertTrue(prefetch(oldestVisibleIndex = OLDEST_ROW - OLDER_PAGE_PREFETCH_ROWS))
        assertTrue(prefetch(oldestVisibleIndex = OLDEST_ROW))
    }

    /** A reader still far from the oldest row does not fetch. */
    @Test
    fun prefetchStaysOffOutsideTheMargin() {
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

    /** Nothing is fetched before the timeline has an anchor, while a page is in flight, or at the end. */
    @Test
    fun prefetchRespectsTheLoadingAndExhaustedGuards() {
        assertFalse(prefetch(anchored = false))
        assertFalse(prefetch(hasMoreBefore = false))
        assertFalse(prefetch(pageInFlight = true))
        assertFalse(prefetch(oldestVisibleIndex = -1))
    }

    /**
     * A page the engine never answered holds the prefetch off, so the reader's retry drives it
     * rather than the scroll frame — the silent stall this screen used to show.
     */
    @Test
    fun prefetchStaysOffWhileBlocked() {
        assertFalse(prefetch(olderPageBlocked = true))
    }

    /**
     * A window parked at the first unread message, or by paging, already ending at the newest message returns to the
     * latest once the reader sees that message, so later sends and arrivals join it live (#4805).
     */
    @Test
    fun aParkedWindowReturnsToTheLatestOnceTheNewestMessageIsOnScreen() {
        assertTrue(returnToLatest())
    }

    /**
     * Nothing returns a window that already follows the latest, one still missing newer rows, one the reader left for
     * history, one mid-page, or one before the transcript's first placement.
     */
    @Test
    fun returnToTheLatestWaitsForEveryCondition() {
        assertFalse(returnToLatest(windowFollowsLatest = true))
        assertFalse(returnToLatest(hasMoreAfter = true))
        assertFalse(returnToLatest(newestMessageVisible = false))
        assertFalse(returnToLatest(pageInFlight = true))
        assertFalse(returnToLatest(anchored = false))
    }

    /** A window that follows the latest parks once the reader settles in history away from the newest message. */
    @Test
    fun aFollowingWindowParksWhenTheReaderSettlesInHistory() {
        assertTrue(park())
    }

    /**
     * Nothing parks a window already parked, a reader still on the newest message, a tail follower whose newest row
     * is briefly off screen, a page in flight, or a transcript before its first placement.
     */
    @Test
    fun parkingWaitsForEveryCondition() {
        assertFalse(park(windowFollowsLatest = false))
        assertFalse(park(newestMessageVisible = true))
        assertFalse(park(readingHistory = false))
        assertFalse(park(pageInFlight = true))
        assertFalse(park(anchored = false))
    }

    /**
     * A confirmed send keeps its local list key, so the park resolves keys through their rows: the newest visible row
     * that maps to a retained message id wins, and rows that map to none, such as day headers, are skipped.
     */
    @Test
    fun theParkAnchorResolvesListKeysThroughTheirRows() {
        val retained = mapOf("local-send" to MESSAGE_ID, "msg:$OTHER_ID" to OTHER_ID)
        val confirmedSendFirst = listOf("day:today", "local-send", "msg:$OTHER_ID")
        assertEquals(MESSAGE_ID, newestVisibleRetainedMessageId(confirmedSendFirst, retained::get))
        val pendingFirst = listOf(null, "pending-local", "msg:$OTHER_ID")
        assertEquals(OTHER_ID, newestVisibleRetainedMessageId(pendingFirst, retained::get))
        assertNull(newestVisibleRetainedMessageId(listOf("day:today"), retained::get))
    }

    /** An ordinary message row yields its id, so MDK can place the page against the reader's row. */
    @Test
    fun messageRowKeyYieldsItsAnchorId() {
        assertEquals(MESSAGE_ID, conversationAnchorMessageId("msg:$MESSAGE_ID"))
    }

    /**
     * Only ids MDK issued may be reported. An optimistic row's local UUID, a header and a malformed
     * key all resolve to no anchor, so the page runs from the current revision.
     */
    @Test
    fun onlyAuthoritativeMessageIdsResolveToAnAnchor() {
        assertNull(conversationAnchorMessageId("msg:0d2b6c1e-4f6a-4b1e-9c1d-3a7f0b2e5c88"))
        assertNull(conversationAnchorMessageId("older-header"))
        assertNull(conversationAnchorMessageId("msg:" + "zz".repeat(32)))
        assertNull(conversationAnchorMessageId(null))
        assertNull(conversationAnchorMessageId(7))
    }

    /**
     * The reversed list emits the older-loading row, the top error row and the top spacer after the
     * messages, so they hold the highest indexes and sit at the oldest end — precisely what is on
     * screen when a page is due. Only a real message row may be chosen as the anchor, so the
     * selection must skip past them rather than take the last visible item.
     */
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
