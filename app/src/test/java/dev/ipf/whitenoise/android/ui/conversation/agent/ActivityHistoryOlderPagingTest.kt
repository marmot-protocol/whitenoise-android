package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationAnchorOutcomeFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.state.ConversationJumpOutcome
import dev.ipf.whitenoise.android.state.ConversationTimelineSubscriptionHandle
import dev.ipf.whitenoise.android.state.ConversationWindowUnchangedReason
import dev.ipf.whitenoise.android.state.InstalledConversationWindow
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.TimelinePageOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Older in the Agent activity sheet must reach rows older than a window opened at its row limit (#6156). MDK pages a
 * saturated window only past a newly reported visible anchor, as its
 * `saturated_history_paging_continues_after_reporting_the_new_visible_anchor` test describes. Anchoring or paging also
 * takes the window out of follow mode until `returnToLatest`, so paging back to the newest rows must restore it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ActivityHistoryOlderPagingTest {
    /** Older on a saturated latest window reports the window's oldest row, then shows a page that starts earlier. */
    @Test
    fun olderOnASaturatedWindowAnchorsItsOldestRowAndLoadsOlderRows() =
        runTest {
            val history = ActivityHistoryWindow()
            val window = SaturatedActivityWindow(rows = rows(300), size = 200, start = 100)
            val collect = launch { history.collect { window } }
            runCurrent()
            assertEquals("row-100", history.rowIds().first())

            assertTrue(history.move(older = true))

            assertEquals(listOf("row-100"), window.anchors)
            assertEquals("row-000", history.rowIds().first())
            assertEquals("row-199", history.rowIds().last())
            collect.cancelAndJoin()
        }

    /** A latest window whose oldest row is also its newest is paged without anchoring it, so live rows still join. */
    @Test
    fun olderNeverAnchorsTheNewestRowOfALatestWindow() =
        runTest {
            val history = ActivityHistoryWindow()
            val window = SaturatedActivityWindow(rows = rows(3), size = 1, start = 2)
            val collect = launch { history.collect { window } }
            runCurrent()

            history.move(older = true)

            assertTrue(window.anchors.isEmpty())
            collect.cancelAndJoin()
        }

    /** Paging Older and then Newer back to the end follows the latest again, so the next live row joins the page. */
    @Test
    fun newerBackToTheEndFollowsLiveRowsAgain() =
        runTest {
            val history = ActivityHistoryWindow()
            val window = SaturatedActivityWindow(rows = rows(301), size = 200, start = 100, live = 300)
            val collect = launch { history.collect { window } }
            runCurrent()
            assertTrue(history.move(older = true))
            assertTrue(history.move(older = false))
            assertEquals("row-299", history.rowIds().last())
            assertFalse(requireNotNull(history.page).hasMoreAfter)

            window.arrive()
            runCurrent()

            assertEquals("row-300", history.rowIds().last())
            assertFalse(requireNotNull(history.page).hasMoreAfter)
            collect.cancelAndJoin()
        }

    /**
     * A return to the latest that ends after the sheet stopped installs nothing over the kept page. A row arrives after
     * the stop, so the late answer differs from the kept page and would show if it were installed.
     */
    @Test
    fun lateReturnToLatestAfterAStopIsIgnored() =
        runTest {
            val history = ActivityHistoryWindow()
            val window = SaturatedActivityWindow(rows = rows(301), size = 200, start = 100, live = 300)
            val collect = launch { history.collect { window } }
            runCurrent()
            assertTrue(history.move(older = true))
            val held = CompletableDeferred<Unit>()
            window.returnHeld = held
            val newer = async { history.move(older = false) }
            runCurrent()
            val kept = history.rowIds()

            collect.cancelAndJoin()
            window.arrive()
            held.complete(Unit)
            runCurrent()

            assertTrue(newer.await())
            assertEquals(kept, history.rowIds())
            assertEquals(1, window.returns)
        }

    /**
     * A Newer page MDK delivers late through the stream, after the request answered not ready, still follows the
     * latest once it reaches the newest rows, so the next live row joins the page.
     */
    @Test
    fun newerPageThatLandsLateThroughTheStreamFollowsLiveRowsAgain() =
        runTest {
            val history = ActivityHistoryWindow()
            val window = SaturatedActivityWindow(rows = rows(301), size = 200, start = 100, live = 300)
            val collect = launch { history.collect { window } }
            runCurrent()
            assertTrue(history.move(older = true))
            window.forwardsLate = true
            history.move(older = false)
            assertEquals("row-000", history.rowIds().first())

            window.deliverLateForwards()
            runCurrent()
            assertEquals(1, window.returns)
            window.arrive()
            runCurrent()

            assertEquals("row-300", history.rowIds().last())
            assertFalse(requireNotNull(history.page).hasMoreAfter)
            collect.cancelAndJoin()
        }

    /**
     * A sheet reopened on a kept older page whose recentered window now reaches the newest rows, here because the chat
     * shrank, follows the latest so the next live row joins the page.
     */
    @Test
    fun recenterThatLandsOnTheNewestRowsFollowsLiveRowsAgain() =
        runTest {
            val history = ActivityHistoryWindow()
            val first = SaturatedActivityWindow(rows = rows(250), size = 200, start = 50)
            val stopped = launch { history.collect { first } }
            runCurrent()
            assertTrue(history.move(older = true))
            assertTrue(requireNotNull(history.page).hasMoreAfter)
            stopped.cancelAndJoin()

            val reopened = SaturatedActivityWindow(rows = rows(201), size = 200, start = 0, live = 200)
            val collect = launch { history.collect { reopened } }
            runCurrent()
            assertEquals(listOf("row-100"), reopened.jumps)
            assertEquals(1, reopened.returns)
            reopened.arrive()
            runCurrent()

            assertEquals("row-200", history.rowIds().last())
            collect.cancelAndJoin()
        }

    /** Ids of the rows on the window's current page, oldest first. */
    private fun ActivityHistoryWindow.rowIds() = requireNotNull(page).messages.map { it.messageIdHex }

    /** Builds [count] agent records with ascending ids `row-000`, `row-001` and so on, oldest first. */
    private fun rows(count: Int): List<TimelineMessageRecordFfi> {
        val template =
            AgentRecordingFixtures
                .load("codex_approval_allowed", events = 6)
                .mapNotNull { it.projected }
                .first { it.agentItem != null }
        return List(count) { index ->
            template.copy(messageIdHex = "row-%03d".format(index), timelineAt = template.timelineAt + index.toULong())
        }
    }

    /**
     * Models MDK's bounded window over [rows]: it holds [size] rows from [start] and shows the first [live] rows, the
     * rest arriving one at a time through [arrive]. It follows the latest until an anchor or page moves it, then holds
     * new rows back as more after until `returnToLatest`. It pages older only past the anchor reported since the last
     * page, returning the same rows otherwise.
     */
    private class SaturatedActivityWindow(
        private val rows: List<TimelineMessageRecordFfi>,
        private val size: Int,
        private var start: Int,
        private var live: Int = rows.size,
    ) : ConversationTimelineSubscriptionHandle {
        val anchors = mutableListOf<String>()
        private var kind = ConversationAnchorKindFfi.LATEST
        private var anchorPending = false
        private val updates = Channel<TimelinePageFfi>(Channel.UNLIMITED)

        /** When set, `returnToLatest` waits for it, so a test can stop the sheet first. */
        var returnHeld: CompletableDeferred<Unit>? = null

        /** When set, a Newer request answers not ready and its page waits for [deliverLateForwards]. */
        var forwardsLate = false
        private var lateForwards = 0

        /** The rows the sheet asked to recenter on, in order. */
        val jumps = mutableListOf<String>()

        /** How many times the sheet asked to follow the latest again. */
        var returns = 0
            private set

        /** The rows currently in the window, with more on either side while the live rows extend past it. */
        private fun page() =
            TimelinePageFfi(
                messages = rows.subList(start, start + size),
                hasMoreBefore = start > 0,
                hasMoreAfter = start + size < live,
            )

        /** Delivers the next row: a following window moves to include it, a parked one reports it as more after. */
        fun arrive() {
            live += 1
            if (kind == ConversationAnchorKindFfi.LATEST) start = live - size
            updates.trySend(page())
        }

        /** Returns the opening window. */
        override fun snapshot(): TimelinePageFfi = page()

        /** Delivers the windows that live arrivals produce. */
        override suspend fun nextWindow(): TimelinePageFfi? = updates.receiveCatching().getOrNull()

        /** Reports the page and its anchor kind, as MDK's installed window does. */
        override fun latestInstalledWindow(): InstalledConversationWindow =
            InstalledConversationWindow(
                page(),
                MarmotWindowTestFakes
                    .conversationFrame("Activity")
                    .copy(anchor = ConversationAnchorOutcomeFfi(kind, 0u)),
            )

        /** Records the anchor and leaves follow mode, keeping the same rows. */
        override suspend fun setVisibleAnchor(messageIdHex: String): TimelinePageFfi {
            anchors += messageIdHex
            kind = ConversationAnchorKindFfi.MESSAGE
            anchorPending = true
            return page()
        }

        /** Moves back by [count] rows only after a new anchor, otherwise answers with the same rows. */
        override suspend fun paginateBackwards(count: UInt): TimelinePageOutcome {
            if (anchorPending) start = (start - count.toInt()).coerceAtLeast(0)
            anchorPending = false
            kind = ConversationAnchorKindFfi.MESSAGE
            return TimelinePageOutcome.Advanced(page())
        }

        /**
         * Moves forward by [count] rows up to the newest live row, staying out of follow mode. With [forwardsLate] it
         * answers not ready and keeps the request for [deliverLateForwards], as MDK does past its deadline.
         */
        override suspend fun paginateForwards(count: UInt): TimelinePageOutcome {
            if (forwardsLate) {
                lateForwards = count.toInt()
                return TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.NOT_READY, page())
            }
            start = (start + count.toInt()).coerceAtMost(live - size)
            kind = ConversationAnchorKindFfi.MESSAGE
            return TimelinePageOutcome.Advanced(page())
        }

        /** Completes the Newer request held by [forwardsLate] and delivers its page through the stream. */
        fun deliverLateForwards() {
            start = (start + lateForwards).coerceAtMost(live - size)
            kind = ConversationAnchorKindFfi.MESSAGE
            updates.trySend(page())
        }

        /** Recenters on the row, kept inside the live rows, and leaves follow mode, as a jump does. */
        override suspend fun jumpToMessage(messageIdHex: String): ConversationJumpOutcome {
            jumps += messageIdHex
            val index = rows.take(live).indexOfFirst { it.messageIdHex == messageIdHex }
            if (index < 0) return ConversationJumpOutcome.Missing
            start = (index - size / 2).coerceIn(0, live - size)
            kind = ConversationAnchorKindFfi.MESSAGE
            return ConversationJumpOutcome.Window(TimelinePageOutcome.Advanced(page()))
        }

        /** Follows the latest again from the newest live rows, after [returnHeld] when a test sets it. */
        override suspend fun returnToLatest(): TimelinePageOutcome {
            returns += 1
            returnHeld?.await()
            kind = ConversationAnchorKindFfi.LATEST
            start = live - size
            return TimelinePageOutcome.Advanced(page())
        }

        /** Nothing to release. */
        override fun close() = Unit
    }
}
