package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Stale chat-list subscription rows must not overwrite a fresher read watermark or resurrect unread counts. */
class ChatListFoldUnreadRegressionTest {
    private val idAnchor = "a".repeat(64)
    private val idMid = "b".repeat(64)
    private val idTail = "c".repeat(64)
    private val idA = "d".repeat(64)
    private val idB = "e".repeat(64)

    @Test
    fun delayedPreMarkReadSubscription_keepsNewerReadWatermarkAndUnread() {
        val folded = foldUnread(row(idTail, 200uL, 0uL, 200uL, idTail), row(idTail, 200uL, 47uL, 50uL, idAnchor))
        assertEquals(0uL, folded.unreadCount)
        assertEquals(false, folded.hasUnread)
        assertEquals(200uL, folded.lastReadTimelineAt)
        assertEquals(idTail, folded.lastReadMessageIdHex)
        assertEquals(idTail, folded.lastMessage?.messageIdHex)
    }

    @Test
    fun incompleteReadTuple_keepsWatermarkAndRejectsInflatedUnread() {
        val folded = foldUnread(row(idTail, 200uL, 0uL, 200uL, idTail), row(idTail, 200uL, 47uL, null, null))
        assertEquals(0uL, folded.unreadCount)
        assertEquals(200uL, folded.lastReadTimelineAt)
        assertEquals(idTail, folded.lastReadMessageIdHex)
    }

    @Test
    fun newLastMessage_adoptsPreviewWhilePreservingNewerReadWatermark() {
        val folded = foldNewMsg(row(idMid, 100uL, 0uL, 100uL, idMid), row(idTail, 200uL, 47uL, 50uL, idAnchor))
        assertEquals(idTail, folded.lastMessage?.messageIdHex)
        assertEquals(100uL, folded.lastReadTimelineAt)
        assertEquals(idMid, folded.lastReadMessageIdHex)
        assertEquals(1uL, folded.unreadCount)
        assertEquals(true, folded.hasUnread)
    }

    @Test
    fun newLastMessage_addsUnreadWhenNeitherRowHasAReadWatermark() {
        val folded = foldNewMsg(row(idMid, 100uL, 0uL, null, null), row(idTail, 200uL, 1uL, null, null))
        assertEquals(1uL, folded.unreadCount)
        assertEquals(true, folded.hasUnread)
        assertEquals(idTail, folded.firstUnreadMessageIdHex)
    }

    @Test
    fun distinctSameSecondLastMessageAddsUnreadRegardlessOfIdentifierOrder() {
        val folded = foldNewMsg(row(idB, 200uL, 0uL, 200uL, idB), row(idA, 200uL, 1uL, 100uL, idAnchor))
        assertEquals(idA, folded.lastMessage?.messageIdHex)
        assertEquals(1uL, folded.unreadCount)
        assertEquals(true, folded.hasUnread)
        assertEquals(idA, folded.firstUnreadMessageIdHex)
        assertEquals(200uL, folded.lastReadTimelineAt)
        assertEquals(idB, folded.lastReadMessageIdHex)
    }

    @Test
    fun lastMessageDeleted_adoptsBackwardPreviewAndPreservesReadWatermark() {
        val folded = foldDeleted(row(idTail, 200uL, 0uL, 200uL, idTail), row(idMid, 100uL, 0uL, 100uL, idMid))
        assertEquals(idMid, folded.lastMessage?.messageIdHex)
        assertEquals(100uL, folded.lastMessage?.timelineAt)
        assertEquals(false, folded.lastMessage?.deleted)
        assertEquals(200uL, folded.lastReadTimelineAt)
        assertEquals(idTail, folded.lastReadMessageIdHex)
        assertEquals(0uL, folded.unreadCount)
    }

    @Test
    fun lastMessageDeleted_adoptsNullPreviewWhenTimelineEmpties() {
        val incoming = row(idMid, 100uL, 0uL, 100uL, idMid, includeLastMessage = false)
        val folded = foldDeleted(row(idTail, 200uL, 0uL, 200uL, idTail), incoming)
        assertNull(folded.lastMessage)
        assertEquals(200uL, folded.lastReadTimelineAt)
        assertEquals(idTail, folded.lastReadMessageIdHex)
    }

    @Test
    fun newLastMessage_incrementsExistingUnreadWhenStaleRead() {
        val current = row(idMid, 100uL, 3uL, 100uL, idMid, firstUnreadMessageIdHex = idA)
        val folded = foldNewMsg(current, row(idTail, 200uL, 47uL, 50uL, idAnchor))
        assertEquals(4uL, folded.unreadCount)
        assertEquals(true, folded.hasUnread)
        assertEquals(idA, folded.firstUnreadMessageIdHex)
    }

    @Test
    fun newLastMessage_setsFirstUnreadToNewMessageWhenWasRead() {
        val incoming = row(idTail, 200uL, 47uL, 50uL, idAnchor, firstUnreadMessageIdHex = idAnchor)
        val folded = foldNewMsg(row(idMid, 100uL, 0uL, 100uL, idMid), incoming)
        assertEquals(1uL, folded.unreadCount)
        assertEquals(idTail, folded.firstUnreadMessageIdHex)
    }

    @Test
    fun newLastMessage_doesNotIncrementWhenReadWatermarkCoversPreview() {
        val folded = foldNewMsg(row(idTail, 200uL, 0uL, 200uL, idTail), row(idTail, 200uL, 47uL, 50uL, idAnchor))
        assertEquals(0uL, folded.unreadCount)
        assertEquals(false, folded.hasUnread)
        assertEquals(200uL, folded.lastReadTimelineAt)
        assertEquals(idTail, folded.lastReadMessageIdHex)
    }

    @Test
    fun newLastMessage_boundedMentionIncrementWhenStaleRead() {
        val current = row(idMid, 100uL, 2uL, 100uL, idMid, unreadMentionCount = 1uL)
        val incoming = row(idTail, 200uL, 47uL, 50uL, idAnchor, unreadMentionCount = 9uL, unreadMention = true)
        val folded = foldNewMsg(current, incoming)
        assertEquals(3uL, folded.unreadCount)
        assertEquals(2uL, folded.unreadMentionCount)
        assertEquals(true, folded.unreadMention)
    }

    @Test
    fun unreadChangedBackfill_increasesUnreadWhenReadTupleIsCurrent() {
        val folded = foldUnread(row(idTail, 200uL, 1uL, 50uL, idAnchor), row(idTail, 200uL, 2uL, 50uL, idAnchor))
        assertEquals(2uL, folded.unreadCount)
        assertEquals(true, folded.hasUnread)
    }

    @Test
    fun freshNewLastMessage_adoptsUnreadWhenReadTupleMatches() {
        val folded = foldNewMsg(row(idMid, 100uL, 1uL, 50uL, idAnchor), row(idTail, 200uL, 2uL, 50uL, idAnchor))
        assertEquals(2uL, folded.unreadCount)
        assertEquals(idTail, folded.lastMessage?.messageIdHex)
    }

    @Test
    fun matchingReadWatermarkAfterMarkRead_normalizesStaleUnreadFields() {
        val current = row(idTail, 200uL, 0uL, 200uL, idTail)
        val staleDelayedRows =
            listOf(
                row(idTail, 200uL, 3uL, 200uL, idTail, unreadMentionCount = 2uL, unreadMention = true).copy(
                    manuallyMarkedUnread = true,
                ),
                row(idTail, 200uL, 0uL, 200uL, idTail, unreadMentionCount = 2uL, unreadMention = true),
            )
        staleDelayedRows.forEach { staleDelayed ->
            val folded = foldUnread(current, staleDelayed)
            assertEquals(0uL, folded.unreadCount)
            assertEquals(false, folded.hasUnread)
            assertNull(folded.firstUnreadMessageIdHex)
            assertEquals(0uL, folded.unreadMentionCount)
            assertEquals(false, folded.unreadMention)
            assertEquals(staleDelayed.manuallyMarkedUnread, folded.manuallyMarkedUnread)
        }
    }

    @Test
    fun equalTimestampLowerReadMessageId_keepsCurrentWatermarkAndUnread() {
        val folded = foldUnread(row(idTail, 200uL, 0uL, 100uL, idB), row(idTail, 200uL, 3uL, 100uL, idA))
        assertEquals(0uL, folded.unreadCount)
        assertEquals(idB, folded.lastReadMessageIdHex)
        assertEquals(100uL, folded.lastReadTimelineAt)
    }

    @Test
    fun unreadCountDivergenceReport_flagsInflatedProjectionWithinLoadedWindow() {
        val report =
            requireNotNull(unreadCountDivergenceReport(3, unreadReceivedRange(1, 4), readAnchorMessageId = "r2"))
        assertEquals(3, report.projectionUnread)
        assertEquals(1, report.timelineUnread)
        assertEquals(3, report.loadedReceivedCount)
    }

    @Test
    fun unreadCountDivergenceReport_isNullWhenProjectionExceedsLoadedWindow() {
        assertNull(unreadCountDivergenceReport(47, unreadReceivedRange(1, 3), readAnchorMessageId = "r1"))
    }

    @Test
    fun unreadCountDivergenceReport_isNullWhenProjectionIsNotAboveTimeline() {
        assertNull(unreadCountDivergenceReport(1, unreadReceivedRange(1, 3), readAnchorMessageId = "r1"))
    }

    private fun foldUnread(
        current: ChatListRowFfi,
        incoming: ChatListRowFfi,
    ) = reduceSubscriptionChatListRow(current, incoming, ChatListUpdateTriggerFfi.UNREAD_CHANGED)

    private fun foldNewMsg(
        current: ChatListRowFfi,
        incoming: ChatListRowFfi,
    ) = reduceSubscriptionChatListRow(current, incoming, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)

    private fun foldDeleted(
        current: ChatListRowFfi,
        incoming: ChatListRowFfi,
    ) = reduceSubscriptionChatListRow(current, incoming, ChatListUpdateTriggerFfi.LAST_MESSAGE_DELETED)

    private fun row(
        messageId: String,
        lastMessageAt: ULong,
        unreadCount: ULong,
        lastReadTimelineAt: ULong?,
        lastReadMessageIdHex: String?,
        includeLastMessage: Boolean = true,
        firstUnreadMessageIdHex: String = messageId,
        unreadMentionCount: ULong = 0uL,
        unreadMention: Boolean = unreadMentionCount > 0uL,
    ) = unreadChatListRow(
        messageId = messageId,
        lastMessageAt = lastMessageAt,
        unreadCount = unreadCount,
        lastReadTimelineAt = lastReadTimelineAt,
        lastReadMessageIdHex = lastReadMessageIdHex,
        includeLastMessage = includeLastMessage,
        firstUnreadMessageIdHex = firstUnreadMessageIdHex,
        unreadMentionCount = unreadMentionCount,
        unreadMention = unreadMention,
    )
}
