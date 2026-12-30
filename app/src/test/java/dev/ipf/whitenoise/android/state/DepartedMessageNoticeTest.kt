package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A message that a loaded page proves gone counts as deleted for a dictated edit or reply. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class DepartedMessageNoticeTest {
    private val rows = (1..4).map { hydratedRecord(hexId(it), (it * 10).toULong(), "row $it") }

    /** The page starts the history without the first row, so that row is gone. */
    @Test
    fun aMessageBeforeTheFinalOlderEdgeIsDeleted() = assertDeletedBy(rows.drop(1), gone = rows.first())

    /** The page ends the history without the last row, so that row is gone. */
    @Test
    fun aMessageAfterTheFinalNewerEdgeIsDeleted() = assertDeletedBy(rows.dropLast(1), gone = rows.last())

    /** The page has the rows on both sides, so the row between them is gone. */
    @Test
    fun aMessageMissingBetweenTwoLoadedOnesIsDeleted() = assertDeletedBy(rows - rows[1], gone = rows[1], hasMore = true)

    /** A page that has more history on that side says nothing about the rows beyond it. */
    @Test
    fun aMessageTheWindowOnlyMovedPastIsNotDeleted() =
        runBlocking {
            withSeededController(rows) { controller ->
                controller.applyTimelinePage(
                    TimelinePageFfi(rows.drop(1), hasMoreBefore = true, hasMoreAfter = false),
                    replaceWindow = false,
                    updatePagination = true,
                )

                assertFalse(controller.lostReplyTarget(rows.first().messageIdHex))
            }
        }

    /** The screen processes a removal at once, but the open reply still has to know of it when Send is tapped. */
    @Test
    fun aProcessedRemovalStaysKnownWhileItsReplyIsOpen() =
        runBlocking {
            withSeededController(rows) { controller ->
                val target = rows[1].messageIdHex
                controller.replyingTo = timelineAppMessage(target)
                controller.pendingTimelineRemovedMessageIds = setOf(target, rows[2].messageIdHex)

                controller.acknowledgeTimelineRemovals(controller.pendingTimelineRemovedMessageIds)

                assertTrue(controller.lostReplyTarget(target))
                controller.replyingTo = null
                controller.acknowledgeTimelineRemovals(controller.pendingTimelineRemovedMessageIds)
                assertEquals(emptySet<String>(), controller.pendingTimelineRemovedMessageIds)
            }
        }

    /** Applies a page with [kept] and expects an edit of, and a reply to, [gone] to be refused. */
    private fun assertDeletedBy(
        kept: List<TimelineMessageRecordFfi>,
        gone: TimelineMessageRecordFfi,
        hasMore: Boolean = false,
    ) = runBlocking {
        withSeededController(rows) { controller ->
            controller.applyTimelinePage(
                TimelinePageFfi(kept, hasMoreBefore = hasMore, hasMoreAfter = hasMore),
                replaceWindow = false,
                updatePagination = true,
            )

            assertEquals(kept.map { it.messageIdHex }, controller.timeline.map { it.record.messageIdHex })
            assertTrue(controller.unsavedEdits.isMessageDeleted(gone.messageIdHex))
            assertTrue(controller.lostReplyTarget(gone.messageIdHex))
        }
    }
}
