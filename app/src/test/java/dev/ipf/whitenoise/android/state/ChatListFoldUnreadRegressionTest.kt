package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Stale chat-list subscription rows must not overwrite a fresher in-memory
 * read watermark or resurrect an inflated [unreadCount]. Exercises
 * [reduceSubscriptionChatListRow] directly.
 */
@Suppress("LargeClass") // Every stale-row regression shares the one reducer fixture and its full native rows.
class ChatListFoldUnreadRegressionTest {
    @Test
    fun delayedPreMarkReadSubscription_keepsNewerReadWatermarkAndUnread() {
        val current = row(idTail, 200uL, 0uL, 200uL, idTail)
        val staleSubscription = row(idTail, 200uL, 47uL, 50uL, idAnchor)
        val folded = reduceSubscriptionChatListRow(current, staleSubscription, ChatListUpdateTriggerFfi.UNREAD_CHANGED)
        assertEquals(0uL, folded.unreadCount)
        assertEquals(false, folded.hasUnread)
        assertEquals(200uL, folded.lastReadTimelineAt)
        assertEquals(idTail, folded.lastReadMessageIdHex)
        assertEquals(idTail, folded.lastMessage?.messageIdHex)
    }

    @Test
    fun incompleteReadTuple_keepsWatermarkAndRejectsInflatedUnread() {
        val current = row(idTail, 200uL, 0uL, 200uL, idTail)
        val staleSubscription = row(idTail, 200uL, 47uL, null, null)
        val folded = reduceSubscriptionChatListRow(current, staleSubscription, ChatListUpdateTriggerFfi.UNREAD_CHANGED)
        assertEquals(0uL, folded.unreadCount)
        assertEquals(200uL, folded.lastReadTimelineAt)
        assertEquals(idTail, folded.lastReadMessageIdHex)
    }

    @Test
    fun newLastMessage_adoptsPreviewWhilePreservingNewerReadWatermark() {
        val current = row(idMid, 100uL, 0uL, 100uL, idMid)
        val incoming = row(idTail, 200uL, 47uL, 50uL, idAnchor)
        val folded = reduceSubscriptionChatListRow(current, incoming, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)
        assertEquals(idTail, folded.lastMessage?.messageIdHex)
        assertEquals(100uL, folded.lastReadTimelineAt)
        assertEquals(idMid, folded.lastReadMessageIdHex)
        assertEquals(1uL, folded.unreadCount)
        assertEquals(true, folded.hasUnread)
    }

    @Test
    fun newLastMessage_addsUnreadWhenNeitherRowHasAReadWatermark() {
        val current = row(idMid, 100uL, 0uL, null, null)
        val incoming = row(idTail, 200uL, 1uL, null, null)
        val folded = reduceSubscriptionChatListRow(current, incoming, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)
        assertEquals(1uL, folded.unreadCount)
        assertEquals(true, folded.hasUnread)
        assertEquals(idTail, folded.firstUnreadMessageIdHex)
    }

    @Test
    fun distinctSameSecondLastMessageAddsUnreadRegardlessOfIdentifierOrder() {
        val current = row(idB, 200uL, 0uL, 200uL, idB)
        val incoming = row(idA, 200uL, 1uL, 100uL, idAnchor)
        val folded = reduceSubscriptionChatListRow(current, incoming, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)
        assertEquals(idA, folded.lastMessage?.messageIdHex)
        assertEquals(1uL, folded.unreadCount)
        assertEquals(true, folded.hasUnread)
        assertEquals(idA, folded.firstUnreadMessageIdHex)
        assertEquals(200uL, folded.lastReadTimelineAt)
        assertEquals(idB, folded.lastReadMessageIdHex)
    }

    @Test
    fun lastMessageDeleted_adoptsBackwardPreviewAndPreservesReadWatermark() {
        val current = row(idTail, 200uL, 0uL, 200uL, idTail)
        val incoming = row(idMid, 100uL, 0uL, 100uL, idMid)
        val folded = reduceSubscriptionChatListRow(current, incoming, ChatListUpdateTriggerFfi.LAST_MESSAGE_DELETED)
        assertEquals(idMid, folded.lastMessage?.messageIdHex)
        assertEquals(100uL, folded.lastMessage?.timelineAt)
        assertEquals(false, folded.lastMessage?.deleted)
        assertEquals(200uL, folded.lastReadTimelineAt)
        assertEquals(idTail, folded.lastReadMessageIdHex)
        assertEquals(0uL, folded.unreadCount)
    }

    @Test
    fun lastMessageDeleted_adoptsNullPreviewWhenTimelineEmpties() {
        val current = row(idTail, 200uL, 0uL, 200uL, idTail)
        val incoming = row(idMid, 100uL, 0uL, 100uL, idMid, includeLastMessage = false)
        val folded = reduceSubscriptionChatListRow(current, incoming, ChatListUpdateTriggerFfi.LAST_MESSAGE_DELETED)
        assertNull(folded.lastMessage)
        assertEquals(200uL, folded.lastReadTimelineAt)
        assertEquals(idTail, folded.lastReadMessageIdHex)
    }

    @Test
    fun newLastMessage_incrementsExistingUnreadWhenStaleRead() {
        val current = row(idMid, 100uL, 3uL, 100uL, idMid, firstUnreadMessageIdHex = idA)
        val incoming = row(idTail, 200uL, 47uL, 50uL, idAnchor)
        val folded = reduceSubscriptionChatListRow(current, incoming, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)
        assertEquals(4uL, folded.unreadCount)
        assertEquals(true, folded.hasUnread)
        assertEquals(idA, folded.firstUnreadMessageIdHex)
    }

    @Test
    fun newLastMessage_setsFirstUnreadToNewMessageWhenWasRead() {
        val current = row(idMid, 100uL, 0uL, 100uL, idMid)
        val incoming = row(idTail, 200uL, 47uL, 50uL, idAnchor, firstUnreadMessageIdHex = idAnchor)
        val folded = reduceSubscriptionChatListRow(current, incoming, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)
        assertEquals(1uL, folded.unreadCount)
        assertEquals(idTail, folded.firstUnreadMessageIdHex)
    }

    @Test
    fun newLastMessage_doesNotIncrementWhenReadWatermarkCoversPreview() {
        val current = row(idTail, 200uL, 0uL, 200uL, idTail)
        val incoming = row(idTail, 200uL, 47uL, 50uL, idAnchor)
        val folded = reduceSubscriptionChatListRow(current, incoming, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)
        assertEquals(0uL, folded.unreadCount)
        assertEquals(false, folded.hasUnread)
        assertEquals(200uL, folded.lastReadTimelineAt)
        assertEquals(idTail, folded.lastReadMessageIdHex)
    }

    @Test
    fun newLastMessage_boundedMentionIncrementWhenStaleRead() {
        val current =
            row(idMid, 100uL, 2uL, unreadMentionCount = 1uL, lastReadTimelineAt = 100uL, lastReadMessageIdHex = idMid)
        val incoming =
            row(
                messageId = idTail,
                lastMessageAt = 200uL,
                unreadCount = 47uL,
                unreadMentionCount = 9uL,
                unreadMention = true,
                lastReadTimelineAt = 50uL,
                lastReadMessageIdHex = idAnchor,
            )
        val folded = reduceSubscriptionChatListRow(current, incoming, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)
        assertEquals(3uL, folded.unreadCount)
        assertEquals(2uL, folded.unreadMentionCount)
        assertEquals(true, folded.unreadMention)
    }

    @Test
    fun unreadChangedBackfill_increasesUnreadWhenReadTupleIsCurrent() {
        val current = row(idTail, 200uL, 1uL, 50uL, idAnchor)
        val delayedBackfill = row(idTail, 200uL, 2uL, 50uL, idAnchor)
        val folded = reduceSubscriptionChatListRow(current, delayedBackfill, ChatListUpdateTriggerFfi.UNREAD_CHANGED)
        assertEquals(2uL, folded.unreadCount)
        assertEquals(true, folded.hasUnread)
    }

    @Test
    fun freshNewLastMessage_adoptsUnreadWhenReadTupleMatches() {
        val current = row(idMid, 100uL, 1uL, 50uL, idAnchor)
        val incoming = row(idTail, 200uL, 2uL, 50uL, idAnchor)
        val folded = reduceSubscriptionChatListRow(current, incoming, ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)
        assertEquals(2uL, folded.unreadCount)
        assertEquals(idTail, folded.lastMessage?.messageIdHex)
    }

    @Test
    fun matchingReadWatermarkAfterMarkRead_normalizesStaleUnreadFields() {
        val current = row(idTail, 200uL, 0uL, 200uL, idTail)
        val staleDelayedRows =
            listOf(
                row(
                    messageId = idTail,
                    lastMessageAt = 200uL,
                    unreadCount = 3uL,
                    lastReadTimelineAt = 200uL,
                    lastReadMessageIdHex = idTail,
                    unreadMentionCount = 2uL,
                    unreadMention = true,
                ).copy(manuallyMarkedUnread = true),
                row(idTail, 200uL, 0uL, 200uL, idTail, unreadMentionCount = 2uL, unreadMention = true),
            )
        staleDelayedRows.forEach { staleDelayed ->
            val folded = reduceSubscriptionChatListRow(current, staleDelayed, ChatListUpdateTriggerFfi.UNREAD_CHANGED)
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
        val current = row(idTail, 200uL, 0uL, 100uL, idB)
        val incoming = row(idTail, 200uL, 3uL, 100uL, idA)
        val folded = reduceSubscriptionChatListRow(current, incoming, ChatListUpdateTriggerFfi.UNREAD_CHANGED)
        assertEquals(0uL, folded.unreadCount)
        assertEquals(idB, folded.lastReadMessageIdHex)
        assertEquals(100uL, folded.lastReadTimelineAt)
    }

    @Test
    fun unreadCountDivergenceReport_flagsInflatedProjectionWithinLoadedWindow() {
        val timeline = listOf(received("r1"), received("r2"), received("r3"))
        val report = unreadCountDivergenceReport(projectionUnread = 3, timeline = timeline, readAnchorMessageId = "r2")
        requireNotNull(report)
        assertEquals(3, report.projectionUnread)
        assertEquals(1, report.timelineUnread)
        assertEquals(3, report.loadedReceivedCount)
    }

    @Test
    fun unreadCountDivergenceReport_isNullWhenProjectionExceedsLoadedWindow() {
        val timeline = listOf(received("r1"), received("r2"))
        assertNull(unreadCountDivergenceReport(projectionUnread = 47, timeline = timeline, readAnchorMessageId = "r1"))
    }

    @Test
    fun unreadCountDivergenceReport_isNullWhenProjectionIsNotAboveTimeline() {
        val timeline = listOf(received("r1"), received("r2"))
        assertNull(unreadCountDivergenceReport(projectionUnread = 1, timeline = timeline, readAnchorMessageId = "r1"))
    }

    private val idAnchor = "a".repeat(64)
    private val idMid = "b".repeat(64)
    private val idTail = "c".repeat(64)
    private val idA = "d".repeat(64)
    private val idB = "e".repeat(64)

    /** Creates a complete row projection for unread-fold ordering and preview assertions. */
    private fun row(
        messageId: String,
        lastMessageAt: ULong,
        unreadCount: ULong,
        lastReadTimelineAt: ULong?,
        lastReadMessageIdHex: String?,
        deleted: Boolean = false,
        includeLastMessage: Boolean = true,
        firstUnreadMessageIdHex: String = messageId,
        unreadMentionCount: ULong = 0uL,
        unreadMention: Boolean = unreadMentionCount > 0uL,
    ) = StateRecords.chatListRow(
        unreadMentionCount = unreadMentionCount,
        unreadMention = unreadMention,
        groupIdHex = "group",
        title = "Chat",
        lastMessage =
            if (includeLastMessage) {
                StateRecords.chatListPreview(
                    messageIdHex = messageId,
                    senderDisplayName = "Sender",
                    timelineAt = lastMessageAt,
                    deleted = deleted,
                )
            } else {
                null
            },
        unreadCount = unreadCount,
        hasUnread = unreadCount > 0uL,
        firstUnreadMessageIdHex = firstUnreadMessageIdHex,
        lastReadMessageIdHex = lastReadMessageIdHex,
        lastReadTimelineAt = lastReadTimelineAt,
        updatedAt = lastMessageAt,
    )

    /** Builds a received peer text message with the given id. */
    private fun received(id: String): TimelineMessage =
        TimelineMessage(
            id = "msg:$id",
            record = StateRecords.messageRecord(messageIdHex = id, sender = "peer"),
            status = MessageStatus.Received,
        )
}
