package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.state.ConversationUnreadBadge.Source
import org.junit.Assert.assertEquals
import org.junit.Test

/** Jump-badge count reconciliation across loaded anchors, off-screen paging holds, and projection arrivals (#2726). */
class ConversationUnreadBadgeTest {
    @Test
    fun loadedAnchorCountsTheReceivedRowsAfterIt() {
        val timeline =
            listOf(
                unreadReceived("r1"),
                unreadReceived("r2"),
                unreadSent("s1"),
                unreadSystem("g1"),
                unreadReceived("r3"),
            )
        val badge = ConversationUnreadBadge().step(timeline, "r2", projection = 40)
        assertEquals(1, badge.count)
        assertEquals(Source.LOADED, badge.source)
        assertEquals("r2", badge.anchorMessageId)
    }

    @Test
    fun pagingTheAnchorOffScreenHoldsTheCount() {
        var badge = ConversationUnreadBadge().step(unreadReceivedRange(150, 200), "r199", projection = 0)
        assertEquals(0, badge.count)
        val pages = listOf(unreadReceivedRange(100, 150), unreadReceivedRange(50, 150), unreadReceivedRange(0, 150))
        val counts =
            pages.map { page ->
                badge = badge.step(page, "r199", projection = 0)
                badge.count
            }
        assertEquals(listOf(0, 0, 0), counts)
        assertEquals(Source.HELD, badge.source)
    }

    @Test
    fun heldCountIgnoresTheLoadedRowsWithoutAProjection() {
        val counted = ConversationUnreadBadge().step(unreadReceivedRange(190, 200), "r197", projection = null)
        assertEquals(2, counted.count)
        val paged = counted.step(unreadReceivedRange(0, 150), "r197", projection = null)
        assertEquals(2, paged.count)
        assertEquals(Source.HELD, paged.source)
    }

    @Test
    fun heldCountRisesOnlyWhenTheProjectionGrows() {
        val counted = ConversationUnreadBadge().step(unreadReceivedRange(190, 200), "r199", projection = 3)
        val history = unreadReceivedRange(0, 150)
        val evicted = counted.step(history, "r199", projection = 3)
        val arrival = evicted.step(history, "r199", projection = 4)
        val markReadCommitted = arrival.step(history, "r199", projection = 0)
        val secondArrival = markReadCommitted.step(history, "r199", projection = 1)
        val thirdArrival = secondArrival.step(history, "r199", projection = 2, tail = false)
        assertEquals(
            listOf(0, 1, 1, 1, 2),
            listOf(evicted, arrival, markReadCommitted, secondArrival, thirdArrival).map { it.count },
        )
    }

    @Test
    fun anchorAdvancingRecountsFromTheLoadedRows() {
        val rows = unreadReceivedRange(0, 10)
        val held =
            ConversationUnreadBadge()
                .step(rows, "r5", projection = null)
                .step(unreadReceivedRange(20, 30), "r5", projection = null)
        assertEquals(4, held.count)
        val advanced = held.step(rows, "r8", projection = null)
        assertEquals(1, advanced.count)
        assertEquals(Source.LOADED, advanced.source)
    }

    @Test
    fun returningToTheLoadedAnchorRecountsExactly() {
        val held =
            ConversationUnreadBadge()
                .step(unreadReceivedRange(0, 10), "r9", projection = 0)
                .step(unreadReceivedRange(20, 30), "r9", projection = 2)
        assertEquals(2, held.count)
        val back = held.step(unreadReceivedRange(0, 13), "r9", projection = 2)
        assertEquals(3, back.count)
        assertEquals(Source.LOADED, back.source)
    }

    @Test
    fun offScreenAnchorNeverSeenLoadedUsesTheProjectionNotTheRows() {
        val history = unreadReceivedRange(0, 150)
        val withProjection = ConversationUnreadBadge().step(history, "r400", projection = 7)
        val withoutProjection = ConversationUnreadBadge().step(history, "r400", projection = null)
        assertEquals(7, withProjection.count)
        assertEquals(Source.PROJECTION, withProjection.source)
        assertEquals(0, withoutProjection.count)
        assertEquals(Source.UNKNOWN, withoutProjection.source)
    }

    @Test
    fun noAnchorTakesTheHigherOfProjectionAndLoadedRows() {
        val loadedOnly = unreadReceivedRange(350, 500)
        val bigBacklog = ConversationUnreadBadge().step(loadedOnly, null, projection = 500)
        val laggingProjection = ConversationUnreadBadge().step(loadedOnly, null, projection = 12)
        val olderPageLanded = bigBacklog.step(unreadReceivedRange(300, 500), null, projection = 500)
        assertEquals(500, bigBacklog.count)
        assertEquals(Source.PROJECTION, bigBacklog.source)
        assertEquals(150, laggingProjection.count)
        assertEquals(500, olderPageLanded.count)
        val counted = ConversationUnreadBadge().step(unreadReceivedRange(0, 50), null, projection = null)
        val morePages = counted.step(unreadReceivedRange(0, 150), null, projection = null)
        assertEquals(50, counted.count)
        assertEquals(Source.LOADED, counted.source)
        assertEquals(150, morePages.count)
    }

    @Test
    fun trimmingTheNewestRowsWhileTheAnchorStaysLoadedHoldsTheCount() {
        val atTail = ConversationUnreadBadge().step(unreadReceivedRange(0, 200), "r99", projection = 100)
        assertEquals(100, atTail.count)
        val trimmed = atTail.step(unreadReceivedRange(0, 150), "r99", projection = 100, tail = false)
        val trimmedAgain = trimmed.step(unreadReceivedRange(0, 120), "r99", projection = 100, tail = false)
        assertEquals(listOf(100, 100), listOf(trimmed.count, trimmedAgain.count))
        assertEquals(Source.HELD, trimmedAgain.source)
    }

    @Test
    fun anchorAdvancingInsideAPartialWindowSubtractsTheRowsRead() {
        val held =
            ConversationUnreadBadge()
                .step(unreadReceivedRange(0, 200), "r99", projection = 100)
                .step(unreadReceivedRange(0, 150), "r99", projection = 100, tail = false)
        val advanced = held.step(unreadReceivedRange(0, 150), "r109", projection = 100, tail = false)
        val backAtTail = advanced.step(unreadReceivedRange(0, 200), "r109", projection = 100)
        assertEquals(90, advanced.count)
        assertEquals(Source.HELD, advanced.source)
        assertEquals(90, backAtTail.count)
        assertEquals(Source.LOADED, backAtTail.source)
    }

    @Test
    fun openingMidHistoryUsesTheProjectionOrHoldsAPartialCount() {
        val rows = unreadReceivedRange(0, 50)
        val projected = ConversationUnreadBadge().step(rows, "r10", projection = 300, tail = false)
        assertEquals(300, projected.count)
        assertEquals(Source.PROJECTION, projected.source)
        val partial = ConversationUnreadBadge().step(rows, "r10", projection = null, tail = false)
        val pagedForward = partial.step(unreadReceivedRange(0, 100), "r10", projection = null, tail = false)
        assertEquals(39, partial.count)
        assertEquals(Source.PARTIAL, partial.source)
        assertEquals(89, pagedForward.count)
        assertEquals(Source.HELD, pagedForward.source)
    }

    @Test
    fun partialCountGrowsTowardsTheTruthAndNeverBelowTheLoadedRows() {
        val partial = ConversationUnreadBadge().step(unreadReceivedRange(0, 50), "r10", projection = null, tail = false)
        assertEquals(39, partial.count)
        val readAll = partial.step(unreadReceivedRange(0, 50), "r49", projection = null, tail = false)
        val pagedForward = readAll.step(unreadReceivedRange(0, 100), "r49", projection = null, tail = false)
        val atTail = pagedForward.step(unreadReceivedRange(0, 300), "r49", projection = null)
        assertEquals(0, readAll.count)
        assertEquals(50, pagedForward.count)
        assertEquals(Source.HELD, pagedForward.source)
        assertEquals(250, atTail.count)
        assertEquals(Source.LOADED, atTail.source)
    }

    @Test
    fun aProjectionCatchingUpWhileHeldIsNotCountedTwice() {
        val counted = ConversationUnreadBadge().step(unreadReceivedRange(0, 30), "r9", projection = 0)
        assertEquals(20, counted.count)
        val held = counted.step(unreadReceivedRange(0, 20), "r9", projection = 0, tail = false)
        val caughtUp = held.step(unreadReceivedRange(0, 20), "r9", projection = 20, tail = false)
        val arrival = caughtUp.step(unreadReceivedRange(0, 20), "r9", projection = 21, tail = false)
        assertEquals(listOf(20, 20, 21), listOf(held, caughtUp, arrival).map { it.count })
    }

    @Test
    fun windowReachingTheTailAndLeavingIsIdempotent() {
        val rows = unreadReceivedRange(0, 40)
        val loaded = ConversationUnreadBadge().step(rows, "r34", projection = 5)
        val held = loaded.step(rows, "r34", projection = 5, tail = false)
        val loadedAgain = held.step(rows, "r34", projection = 5)
        val states = listOf(loaded, held, loadedAgain)
        assertEquals(listOf(5, 5, 5), states.map { it.count })
        assertEquals(listOf(Source.LOADED, Source.HELD, Source.LOADED), states.map { it.source })
    }

    @Test
    fun noAnchorInAPartialWindowGrowsWithEveryPage() {
        val partial = ConversationUnreadBadge().step(unreadReceivedRange(0, 50), null, projection = null, tail = false)
        val paged = partial.step(unreadReceivedRange(0, 100), null, projection = null, tail = false)
        val atTail = paged.step(unreadReceivedRange(0, 120), null, projection = null)
        assertEquals(Source.PARTIAL, partial.source)
        assertEquals(listOf(50, 100, 120), listOf(partial, paged, atTail).map { it.count })
        assertEquals(Source.HELD, atTail.source)
    }

    @Test
    fun aProjectionDecreaseWithNothingReadHoldsTheCount() {
        val rows = unreadReceivedRange(0, 50)
        val opened = ConversationUnreadBadge().step(rows, "r10", projection = 300, tail = false)
        val commitLanded = opened.step(rows, "r10", projection = 250, tail = false)
        val partialRecovery = commitLanded.step(rows, "r10", projection = 260, tail = false)
        val arrivals = partialRecovery.step(rows, "r10", projection = 310, tail = false)
        val readOn = arrivals.step(rows, "r20", projection = 310, tail = false)
        assertEquals(
            listOf(300, 300, 300, 310),
            listOf(opened, commitLanded, partialRecovery, arrivals).map { it.count },
        )
        assertEquals(Source.PROJECTION, arrivals.source)
        assertEquals(300, readOn.count)
        assertEquals(Source.HELD, readOn.source)
    }

    private fun ConversationUnreadBadge.step(
        timeline: List<TimelineMessage>,
        anchor: String?,
        projection: Int?,
        tail: Boolean = true,
    ) = reconcile(timeline, anchor, projectionUnread = projection, windowReachesTail = tail)
}
