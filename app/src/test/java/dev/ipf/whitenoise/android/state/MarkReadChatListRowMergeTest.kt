package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MarkReadChatListRowMergeTest {
    @Test
    fun replacesStaleUnreadWhenLastMessageMatches() {
        val current = row(lastMessageAt = 100uL, unreadCount = 3uL, lastReadTimelineAt = 50uL)
        val incoming =
            row(lastMessageAt = 100uL, unreadCount = 0uL, lastReadTimelineAt = 100uL, lastReadMessageIdHex = "read-100")
        assertEquals(incoming, mergeMarkReadChatListRow(current, incoming))
    }

    @Test
    fun rejectsSupersededReadWatermark() {
        val current =
            row(lastMessageAt = 100uL, unreadCount = 0uL, lastReadTimelineAt = 200uL, lastReadMessageIdHex = "read-200")
        val incoming =
            row(lastMessageAt = 100uL, unreadCount = 3uL, lastReadTimelineAt = 100uL, lastReadMessageIdHex = "read-100")
        assertNull(mergeMarkReadChatListRow(current, incoming))
    }

    @Test
    fun preservesCompleteReadWatermarkWhenIncomingIdMissing() {
        val current =
            row(lastMessageAt = 100uL, unreadCount = 0uL, lastReadTimelineAt = 100uL, lastReadMessageIdHex = idB)
        val incoming =
            row(lastMessageAt = 100uL, unreadCount = 0uL, lastReadTimelineAt = 100uL, lastReadMessageIdHex = null)
        val merged = requireNotNull(mergeMarkReadChatListRow(current, incoming))
        assertEquals(100uL, merged.lastReadTimelineAt)
        assertEquals(idB, merged.lastReadMessageIdHex)
    }

    @Test
    fun preservesCurrentLastMessageWhenIncomingLastMessageNull() {
        val current =
            row(
                messageId = idB,
                lastMessageAt = 100uL,
                unreadCount = 0uL,
                lastReadTimelineAt = 50uL,
                lastReadMessageIdHex = "read-50",
            )
        val incoming =
            row(
                messageId = idB,
                lastMessageAt = 100uL,
                unreadCount = 0uL,
                lastReadTimelineAt = 100uL,
                lastReadMessageIdHex = idB,
                includeLastMessage = false,
            )
        val merged = requireNotNull(mergeMarkReadChatListRow(current, incoming))
        assertEquals(idB, merged.lastMessage?.messageIdHex)
        assertEquals(idB, merged.lastReadMessageIdHex)
        assertEquals(100uL, merged.lastReadTimelineAt)
    }

    @Test
    fun rejectsEqualTimestampLowerReadMessageIdWatermark() {
        val current =
            row(lastMessageAt = 100uL, unreadCount = 0uL, lastReadTimelineAt = 100uL, lastReadMessageIdHex = idB)
        val incoming =
            row(lastMessageAt = 100uL, unreadCount = 3uL, lastReadTimelineAt = 100uL, lastReadMessageIdHex = idA)
        assertNull(mergeMarkReadChatListRow(current, incoming))
    }

    @Test
    fun clearsUnreadWhenReadPointerCoversEqualTimestampHigherLastMessage() {
        val current =
            row(
                messageId = idB,
                lastMessageAt = 100uL,
                unreadCount = 1uL,
                unreadMentionCount = 1uL,
                lastReadTimelineAt = 50uL,
            )
        val incoming =
            row(
                messageId = idA,
                lastMessageAt = 100uL,
                unreadCount = 0uL,
                lastReadTimelineAt = 100uL,
                lastReadMessageIdHex = idB,
            )
        val merged = requireNotNull(mergeMarkReadChatListRow(current, incoming))
        assertEquals(idB, merged.lastMessage?.messageIdHex)
        assertEquals(0uL, merged.unreadCount)
        assertEquals(false, merged.hasUnread)
        assertEquals(null, merged.firstUnreadMessageIdHex)
        assertEquals(0uL, merged.unreadMentionCount)
        assertEquals(false, merged.unreadMention)
        assertEquals(idB, merged.lastReadMessageIdHex)
        assertEquals(100uL, merged.lastReadTimelineAt)
    }

    @Test
    fun clearsUnreadWhenReadPointerCoversNewerRetainedLastMessage() {
        val current =
            row(
                messageId = "msg-new",
                lastMessageAt = 200uL,
                unreadCount = 2uL,
                unreadMentionCount = 1uL,
                lastReadTimelineAt = 100uL,
            )
        val incoming =
            row(
                messageId = "msg-old",
                lastMessageAt = 100uL,
                unreadCount = 0uL,
                lastReadTimelineAt = 200uL,
                lastReadMessageIdHex = "msg-new",
            )
        val merged = requireNotNull(mergeMarkReadChatListRow(current, incoming))
        assertEquals("msg-new", merged.lastMessage?.messageIdHex)
        assertEquals(0uL, merged.unreadCount)
        assertEquals(false, merged.hasUnread)
        assertEquals(null, merged.firstUnreadMessageIdHex)
        assertEquals(0uL, merged.unreadMentionCount)
        assertEquals(false, merged.unreadMention)
        assertEquals("msg-new", merged.lastReadMessageIdHex)
        assertEquals(200uL, merged.lastReadTimelineAt)
    }

    @Test
    fun preservesManualUnreadWhenClearingReadDerivedFields() {
        val current =
            row(
                messageId = idB,
                lastMessageAt = 100uL,
                unreadCount = 1uL,
                lastReadTimelineAt = 50uL,
                manuallyMarkedUnread = true,
            )
        val incoming =
            row(
                messageId = idA,
                lastMessageAt = 100uL,
                unreadCount = 0uL,
                lastReadTimelineAt = 100uL,
                lastReadMessageIdHex = idB,
                manuallyMarkedUnread = true,
            )
        val merged = requireNotNull(mergeMarkReadChatListRow(current, incoming))
        assertEquals(0uL, merged.unreadCount)
        assertEquals(false, merged.hasUnread)
        assertEquals(true, merged.manuallyMarkedUnread)
    }

    @Test
    fun preservesNewerLastMessageWhileAdvancingReadPointer() {
        val current = row(messageId = "msg-new", lastMessageAt = 200uL, unreadCount = 1uL, lastReadTimelineAt = 100uL)
        val incoming =
            row(
                messageId = "msg-old",
                lastMessageAt = 100uL,
                unreadCount = 0uL,
                lastReadTimelineAt = 150uL,
                lastReadMessageIdHex = "read-150",
            )
        val merged = requireNotNull(mergeMarkReadChatListRow(current, incoming))
        assertEquals("msg-new", merged.lastMessage?.messageIdHex)
        assertEquals(1uL, merged.unreadCount)
        assertEquals("read-150", merged.lastReadMessageIdHex)
        assertEquals(150uL, merged.lastReadTimelineAt)
    }

    /** Preserves MDK's unread and mention fields when a later MLS epoch arrives with an earlier timestamp. */
    @Test
    fun preservesLaterEpochEarlierTimestampUnreadAndMentionsFromMarkRead() {
        val current =
            row(
                messageId = "message-7",
                lastMessageAt = 200uL,
                unreadCount = 1uL,
                lastReadTimelineAt = 50uL,
                lastReadMessageIdHex = "message-0",
            )
        val incoming =
            row(
                messageId = "message-8",
                lastMessageAt = 150uL,
                unreadCount = 1uL,
                unreadMentionCount = 1uL,
                lastReadTimelineAt = 200uL,
                lastReadMessageIdHex = "message-7",
            )
        val merged = requireNotNull(mergeMarkReadChatListRow(current, incoming))
        assertEquals("message-8", merged.lastMessage?.messageIdHex)
        assertEquals(1uL, merged.unreadCount)
        assertEquals(true, merged.hasUnread)
        assertEquals("message-8", merged.firstUnreadMessageIdHex)
        assertEquals(1uL, merged.unreadMentionCount)
        assertEquals(true, merged.unreadMention)
        assertEquals("message-7", merged.lastReadMessageIdHex)
        assertEquals(200uL, merged.lastReadTimelineAt)
    }

    private val idA = "a".repeat(64)
    private val idB = "b".repeat(64)

    /** Builds a chat list row with the given last message, unread counts and read marker. */
    private fun row(
        messageId: String = "msg",
        lastMessageAt: ULong,
        unreadCount: ULong,
        unreadMentionCount: ULong = 0uL,
        lastReadTimelineAt: ULong? = null,
        lastReadMessageIdHex: String? = null,
        includeLastMessage: Boolean = true,
        manuallyMarkedUnread: Boolean = false,
    ) = stateBChatRow().copy(
        unreadMentionCount = unreadMentionCount,
        unreadMention = unreadMentionCount > 0uL,
        groupIdHex = "group",
        title = "Chat",
        lastMessage =
            if (includeLastMessage) {
                stateBChatPreview().copy(
                    messageIdHex = messageId,
                    sender = "sender",
                    senderDisplayName = "Sender",
                    plaintext = "hello",
                    timelineAt = lastMessageAt,
                )
            } else {
                null
            },
        unreadCount = unreadCount,
        hasUnread = unreadCount > 0uL,
        firstUnreadMessageIdHex = messageId.takeIf { unreadCount > 0uL },
        lastReadMessageIdHex = lastReadMessageIdHex,
        lastReadTimelineAt = lastReadTimelineAt,
        updatedAt = lastMessageAt,
        manuallyMarkedUnread = manuallyMarkedUnread,
        lifecycleState = dev.ipf.marmotkit.GroupLifecycleStateFfi.STABLE,
    )
}
