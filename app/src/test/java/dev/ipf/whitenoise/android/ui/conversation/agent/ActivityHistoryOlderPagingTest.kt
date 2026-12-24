package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationAnchorOutcomeFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.state.ConversationTimelineSubscriptionHandle
import dev.ipf.whitenoise.android.state.InstalledConversationWindow
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.TimelinePageOutcome
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Older in the Agent activity sheet must reach rows older than a window opened at its row limit (#6156). MDK pages a
 * saturated window only past a newly reported visible anchor, as its
 * `saturated_history_paging_continues_after_reporting_the_new_visible_anchor` test describes.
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
     * Models MDK's bounded window over [rows]: it holds [size] rows from [start], follows the latest until an anchor is
     * reported, and pages older only past the anchor reported since the last page, returning the same rows otherwise.
     */
    private class SaturatedActivityWindow(
        private val rows: List<TimelineMessageRecordFfi>,
        private val size: Int,
        private var start: Int,
    ) : ConversationTimelineSubscriptionHandle {
        val anchors = mutableListOf<String>()
        private var kind = ConversationAnchorKindFfi.LATEST
        private var anchorPending = false

        /** The rows currently in the window, with more before while older rows exist. */
        private fun page() =
            TimelinePageFfi(
                messages = rows.subList(start, start + size),
                hasMoreBefore = start > 0,
                hasMoreAfter = start + size < rows.size,
            )

        /** Returns the opening window. */
        override fun snapshot(): TimelinePageFfi = page()

        /** Holds the stream open without live replacements. */
        override suspend fun nextWindow(): TimelinePageFfi? = awaitCancellation()

        /** Reports the page and its anchor kind, as MDK's installed window does. */
        override fun latestInstalledWindow(): InstalledConversationWindow =
            InstalledConversationWindow(
                page(),
                MarmotWindowTestFakes
                    .conversationFrame("Activity")
                    .copy(anchor = ConversationAnchorOutcomeFfi(kind, 0u)),
            )

        /** Records the anchor and leaves tail mode, keeping the same rows. */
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
            return TimelinePageOutcome.Advanced(page())
        }

        /** Not used by these tests. */
        override suspend fun paginateForwards(count: UInt): TimelinePageOutcome = TimelinePageOutcome.Advanced(page())

        /** Nothing to release. */
        override fun close() = Unit
    }
}
