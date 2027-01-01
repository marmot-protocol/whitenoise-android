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

    /** A page that agrees with too few loaded rows to extend them replaces them, and proves the same rows gone. */
    @Test
    fun aReplacedWindowNamesTheRowsBeyondItsFinalEdges() {
        val inner = listOf(rows[1], rows[3])
        assertGoneAfterReplacement(TimelinePageFfi(inner, hasMoreBefore = false, hasMoreAfter = true), 0, 2)
        assertGoneAfterReplacement(TimelinePageFfi(rows - rows[1] - rows[3], true, hasMoreAfter = false), 1, 3)
        assertGoneAfterReplacement(TimelinePageFfi(rows - rows[1], hasMoreBefore = true, hasMoreAfter = true), 1)
    }

    /** A page that is the whole history proves every missing row gone, also when it is empty or shares no row. */
    @Test
    fun aReplacementWithTheWholeHistoryNamesEveryMissingRow() {
        val other = hydratedRecord(hexId(9), 90uL, "other")
        assertGoneAfterReplacement(TimelinePageFfi(emptyList(), false, hasMoreAfter = false), 0, 1, 2, 3)
        assertGoneAfterReplacement(TimelinePageFfi(listOf(other), false, hasMoreAfter = false), 0, 1, 2, 3)
    }

    /** Another part of the history, or rows in another order, say nothing about the rows that they lack. */
    @Test
    fun aReplacementElsewhereNamesNoRow() {
        val other = hydratedRecord(hexId(9), 90uL, "other")
        assertGoneAfterReplacement(TimelinePageFfi(listOf(other), hasMoreBefore = true, hasMoreAfter = true))
        assertGoneAfterReplacement(TimelinePageFfi(listOf(other), hasMoreBefore = false, hasMoreAfter = true))
        assertGoneAfterReplacement(TimelinePageFfi(listOf(rows[3], rows[1]), hasMoreBefore = true, hasMoreAfter = true))
    }

    /** The screen processes the notice at once, while an open reply or edit can ask about the message much later. */
    @Test
    fun aProcessedRemovalStaysKnownWithoutHoldingUpTheTimeline() =
        runBlocking {
            withSeededController(rows) { controller ->
                val target = rows[1].messageIdHex
                controller.replyingTo = timelineAppMessage(target)
                controller.removeDepartedRows(setOf(target))

                controller.acknowledgeTimelineRemovals(controller.pendingTimelineRemovedMessageIds)

                assertEquals(emptySet<String>(), controller.pendingTimelineRemovedMessageIds)
                assertTrue(controller.lostReplyTarget(target))
            }
        }

    /** A queued dictation revalidates the reply even while the deleted row is still selected. */
    @Test
    fun dictationReplyBecomesUnavailableWhenItsSelectedMessageIsDeleted() =
        runBlocking {
            withSeededController(rows) { controller ->
                val account = checkNotNull(controller.boundAccountRef)
                val group = controller.group.groupIdHex
                val target = rows[1].messageIdHex
                val mounts = MountedConversationControllers().apply { attach(controller) }
                controller.replyingTo = timelineAppMessage(target)
                assertEquals(true, mounts.dictationReplyTarget(account, group, target).available)

                controller.removeDepartedRows(setOf(target))
                // Model a stale composer selection after the timeline has processed the deletion.
                controller.replyingTo = timelineAppMessage(target)

                assertEquals(target, controller.replyingTo?.messageIdHex)
                assertEquals(false, mounts.dictationReplyTarget(account, group, target).available)
            }
        }

    /** A message that a later page holds again is not deleted. */
    @Test
    fun aMessageThatComesBackIsNoLongerDeleted() =
        runBlocking {
            withSeededController(rows) { controller ->
                val target = rows[1].messageIdHex
                controller.removeDepartedRows(setOf(target))
                controller.acknowledgeTimelineRemovals(controller.pendingTimelineRemovedMessageIds)

                controller.applyTimelinePage(TimelinePageFfi(rows, false, false), false, updatePagination = true)

                assertFalse(controller.lostReplyTarget(target))
            }
        }

    /** A deleted message still has a row, but the loaded window can leave that row behind. */
    @Test
    fun aDeletedMessageStaysKnownAfterItsRowLeavesTheWindow() =
        runBlocking {
            val deleted = rows.map { if (it == rows[1]) it.copy(deleted = true) else it }
            val elsewhere = TimelinePageFfi(listOf(hydratedRecord(hexId(9), 90uL, "other")), true, true)
            withSeededController(deleted) { controller ->
                controller.applyTimelinePage(elsewhere, replaceWindow = true, updatePagination = true)

                assertTrue(controller.lostReplyTarget(rows[1].messageIdHex))
                assertFalse(controller.lostReplyTarget(rows[2].messageIdHex))
            }
        }

    /** The open reply and edit left the window before the history ended without them, so no loaded row shows it. */
    @Test
    fun anEmptyHistoryNamesTheOpenReplyAndEditOutsideTheWindow() = assertOpenTargetsAfterWholeHistory(gone = true) {}

    /** A message that this device still sends is missing from the page only because the page is older. */
    @Test
    fun anOpenTargetThatASendStillOwnsIsNotGone() {
        assertOpenTargetsAfterWholeHistory(gone = false) { ids ->
            ids.forEach { pendingProjectionsAwaitingBridge[it] = rows.first().copy(messageIdHex = it) }
        }
        assertOpenTargetsAfterWholeHistory(gone = false) { ids ->
            ids.forEach { optimisticMessages["msg:$it"] = pending(it) }
        }
        assertOpenTargetsAfterWholeHistory(gone = false) { ids -> ids.forEach { accept(it, "token-$it") } }
    }

    /** An accepted send whose row was removed since protects its message no longer. */
    @Test
    fun anAcceptedSendWithoutARowDoesNotKeepItsMessage() =
        assertOpenTargetsAfterWholeHistory(gone = true) { ids ->
            ids.forEach {
                accept(it, "token-$it")
                optimisticMessages.remove("msg:token-$it")
            }
        }

    /** The send of [token] was accepted as [id], and its row still has the token because its own row did not arrive. */
    private fun ConversationController.accept(
        id: String,
        token: String,
    ) {
        optimisticMessages["msg:$token"] = pending(token)
        acceptedPendingTextOptimisticIds[id] = token
    }

    /** The optimistic row of a send with the event ID [id]. */
    private fun pending(id: String) = TimelineMessage("msg:$id", timelineAppMessage(id), MessageStatus.Pending)

    /** Moves the window past an open reply and edit, runs [prepare] with their IDs and applies an empty history. */
    private fun assertOpenTargetsAfterWholeHistory(
        gone: Boolean,
        prepare: ConversationController.(List<String>) -> Unit,
    ) = runBlocking {
        withSeededController(rows) { controller ->
            val (reply, edited) = rows.take(2).map { it.messageIdHex }
            controller.beginMessageEdit(edited)
            controller.replyingTo = timelineAppMessage(reply)
            val elsewhere = TimelinePageFfi(listOf(hydratedRecord(hexId(9), 90uL, "other")), true, true)
            controller.applyTimelinePage(elsewhere, replaceWindow = true, updatePagination = true)
            assertFalse(controller.lostReplyTarget(reply))
            assertFalse(controller.unsavedEdits.isMessageDeleted(edited))
            controller.prepare(listOf(reply, edited))

            controller.applyTimelinePage(TimelinePageFfi(emptyList(), false, false), true, updatePagination = true)

            assertEquals(gone, controller.lostReplyTarget(reply))
            assertEquals(gone, controller.unsavedEdits.isMessageDeleted(edited))
        }
    }

    /** Replaces the loaded rows with [page] and expects exactly the rows at [gone] to count as deleted. */
    private fun assertGoneAfterReplacement(
        page: TimelinePageFfi,
        vararg gone: Int,
    ) = runBlocking {
        withSeededController(rows) { controller ->
            controller.applyTimelinePage(page, replaceWindow = true, updatePagination = true)

            assertEquals(page.messages.map { it.messageIdHex }, controller.timeline.map { it.record.messageIdHex })
            assertEquals(gone.toList(), rows.indices.filter { controller.lostReplyTarget(rows[it].messageIdHex) })
            assertEquals(
                gone.toList(),
                rows.indices.filter { controller.unsavedEdits.isMessageDeleted(rows[it].messageIdHex) },
            )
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
