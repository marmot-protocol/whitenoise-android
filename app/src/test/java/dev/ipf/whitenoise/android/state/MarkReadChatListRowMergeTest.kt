package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MarkReadChatListRowMergeTest {
    private val idA = "a".repeat(64)
    private val idB = "b".repeat(64)

    @Test
    fun replacesStaleUnreadWhenLastMessageMatches() {
        val current = row(100uL, 3uL, 50uL)
        val incoming = row(100uL, 0uL, 100uL, "read-100")
        assertEquals(incoming, mergeMarkReadChatListRow(current, incoming))
    }

    @Test
    fun rejectsSupersededReadWatermark() {
        val current = row(100uL, 0uL, 200uL, "read-200")
        val incoming = row(100uL, 3uL, 100uL, "read-100")
        assertNull(mergeMarkReadChatListRow(current, incoming))
    }

    @Test
    fun preservesCompleteReadWatermarkWhenIncomingIdMissing() {
        val merged = requireNotNull(mergeMarkReadChatListRow(row(100uL, 0uL, 100uL, idB), row(100uL, 0uL, 100uL, null)))
        assertEquals(100uL, merged.lastReadTimelineAt)
        assertEquals(idB, merged.lastReadMessageIdHex)
    }

    @Test
    fun preservesCurrentLastMessageWhenIncomingLastMessageNull() {
        val current = row(100uL, 0uL, 50uL, "read-50", messageId = idB)
        val incoming = row(100uL, 0uL, 100uL, idB, messageId = idB, includeLastMessage = false)
        val merged = requireNotNull(mergeMarkReadChatListRow(current, incoming))
        assertEquals(idB, merged.lastMessage?.messageIdHex)
        assertEquals(idB, merged.lastReadMessageIdHex)
        assertEquals(100uL, merged.lastReadTimelineAt)
    }

    @Test
    fun rejectsEqualTimestampLowerReadMessageIdWatermark() {
        assertNull(mergeMarkReadChatListRow(row(100uL, 0uL, 100uL, idB), row(100uL, 3uL, 100uL, idA)))
    }

    @Test
    fun clearsUnreadWhenReadPointerCoversEqualTimestampHigherLastMessage() {
        val current = row(100uL, 1uL, 50uL, messageId = idB, unreadMentionCount = 1uL)
        val incoming = row(100uL, 0uL, 100uL, idB, messageId = idA)
        assertClearedUnread(requireNotNull(mergeMarkReadChatListRow(current, incoming)), idB, 100uL)
    }

    @Test
    fun clearsUnreadWhenReadPointerCoversNewerRetainedLastMessage() {
        val current = row(200uL, 2uL, 100uL, messageId = "msg-new", unreadMentionCount = 1uL)
        val incoming = row(100uL, 0uL, 200uL, "msg-new", messageId = "msg-old")
        assertClearedUnread(requireNotNull(mergeMarkReadChatListRow(current, incoming)), "msg-new", 200uL)
    }

    @Test
    fun preservesManualUnreadWhenClearingReadDerivedFields() {
        val current = row(100uL, 1uL, 50uL, messageId = idB, manuallyMarkedUnread = true)
        val incoming = row(100uL, 0uL, 100uL, idB, messageId = idA, manuallyMarkedUnread = true)
        val merged = requireNotNull(mergeMarkReadChatListRow(current, incoming))
        assertEquals(0uL, merged.unreadCount)
        assertEquals(false, merged.hasUnread)
        assertEquals(true, merged.manuallyMarkedUnread)
    }

    @Test
    fun preservesNewerLastMessageWhileAdvancingReadPointer() {
        val current = row(200uL, 1uL, 100uL, messageId = "msg-new")
        val incoming = row(100uL, 0uL, 150uL, "read-150", messageId = "msg-old")
        val merged = requireNotNull(mergeMarkReadChatListRow(current, incoming))
        assertEquals("msg-new", merged.lastMessage?.messageIdHex)
        assertEquals(1uL, merged.unreadCount)
        assertEquals("read-150", merged.lastReadMessageIdHex)
        assertEquals(150uL, merged.lastReadTimelineAt)
    }

    private fun row(
        lastMessageAt: ULong,
        unreadCount: ULong,
        lastReadTimelineAt: ULong? = null,
        lastReadMessageIdHex: String? = null,
        messageId: String = "msg",
        unreadMentionCount: ULong = 0uL,
        includeLastMessage: Boolean = true,
        manuallyMarkedUnread: Boolean = false,
    ) = unreadChatListRow(
        messageId = messageId,
        lastMessageAt = lastMessageAt,
        unreadCount = unreadCount,
        lastReadTimelineAt = lastReadTimelineAt,
        lastReadMessageIdHex = lastReadMessageIdHex,
        includeLastMessage = includeLastMessage,
        unreadMentionCount = unreadMentionCount,
        manuallyMarkedUnread = manuallyMarkedUnread,
    )

    private fun assertClearedUnread(
        merged: ChatListRowFfi,
        expectedId: String,
        expectedAt: ULong,
    ) {
        assertEquals(expectedId, merged.lastMessage?.messageIdHex)
        assertEquals(0uL, merged.unreadCount)
        assertEquals(false, merged.hasUnread)
        assertEquals(null, merged.firstUnreadMessageIdHex)
        assertEquals(0uL, merged.unreadMentionCount)
        assertEquals(false, merged.unreadMention)
        assertEquals(expectedId, merged.lastReadMessageIdHex)
        assertEquals(expectedAt, merged.lastReadTimelineAt)
    }
}
