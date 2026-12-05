package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationAutoReadResumeTest {
    @Test
    fun returnsOnlyRowsThatArrivedAfterBackgroundCursor() {
        val beforePause = listOf(message("one", 1uL), message("two", 2uL))
        val cursor = conversationAutoReadCursor(beforePause)
        val afterResume = beforePause + listOf(message("three", 3uL), message("four", 4uL))

        assertEquals(
            listOf("three", "four"),
            conversationMessagesAfterAutoReadCursor(afterResume, cursor).map { it.record.messageIdHex },
        )
    }

    @Test
    fun emptyConversationCursorIncludesFirstBackgroundArrivals() {
        val cursor = conversationAutoReadCursor(emptyList())

        assertEquals(
            listOf("first"),
            conversationMessagesAfterAutoReadCursor(listOf(message("first", 1uL)), cursor)
                .map { it.record.messageIdHex },
        )
    }

    @Test
    fun timelineOrderRecoversWhenBoundedWindowTrimmedCursorRow() {
        val cursor = conversationAutoReadCursor(listOf(message("trimmed", 10uL)))
        val reloadedWindow = listOf(message("new-11", 11uL), message("new-12", 12uL))

        assertEquals(
            listOf("new-11", "new-12"),
            conversationMessagesAfterAutoReadCursor(reloadedWindow, cursor).map { it.record.messageIdHex },
        )
    }

    @Test
    fun prependingOlderHistoryDoesNotLookLikeBackgroundArrival() {
        val current = listOf(message("one", 1uL), message("two", 2uL))
        val cursor = conversationAutoReadCursor(current)
        val withOlderHistory = listOf(message("older", 0uL)) + current

        assertEquals(emptyList<TimelineMessage>(), conversationMessagesAfterAutoReadCursor(withOlderHistory, cursor))
    }

    /** Projected rows carry timeline order 0, so a replaced tail must anchor on an earlier handled row. */
    @Test
    fun aSentMessageThatTakesItsConfirmedIdKeepsTheReplyAfterIt() {
        val sent = message("temp", 0uL)
        val cursor = conversationAutoReadCursor(listOf(message("one", 0uL), sent))
        val confirmed = listOf(message("one", 0uL), message("confirmed", 0uL), message("reply", 0uL))

        assertEquals(
            listOf("confirmed", "reply"),
            conversationMessagesAfterAutoReadCursor(confirmed, cursor).map { it.record.messageIdHex },
        )
    }

    @Test
    fun anExpiredTailRowDoesNotDropTheRowsAfterIt() {
        val cursor = conversationAutoReadCursor(listOf(message("one", 0uL), message("expiring", 0uL)))
        val afterExpiry = listOf(message("one", 0uL), message("new", 0uL))

        assertEquals(
            listOf("new"),
            conversationMessagesAfterAutoReadCursor(afterExpiry, cursor).map { it.record.messageIdHex },
        )
    }

    /** Builds a received message with the given id and timeline order. */
    private fun message(
        id: String,
        timelineOrder: ULong,
    ): TimelineMessage =
        TimelineMessage(
            id = "msg:$id",
            record =
                AppMessageRecordFfi(
                    invalidated = false,
                    messageIdHex = id,
                    direction = "received",
                    groupIdHex = "group",
                    sender = "alice",
                    plaintext = "text-$id",
                    contentTokens =
                        MarkdownDocumentFfi(
                            truncated = false,
                            blocks = emptyList(),
                            blankLinesBefore = ByteArray(0),
                        ),
                    kind = 9uL,
                    tags = emptyList(),
                    sourceEpoch = null,
                    retentionSeconds = null,
                    retentionExpiresAt = null,
                    recordedAt = timelineOrder,
                    receivedAt = timelineOrder,
                    sticker = null,
                ),
            status = MessageStatus.Received,
            timelineOrder = timelineOrder,
        )
}
