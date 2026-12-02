package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.projectedTimelineMessage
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

    /** An already-open conversation must speak incoming rows, never its own sends. */
    @Test
    fun liveIncomingRowsExcludeOwnMessagesAndDeletedOrInvalidatedRows() {
        val open = listOf(message("seen", 1uL))
        val cursor = conversationAutoReadCursor(open)
        val afterOpen =
            open +
                listOf(
                    message("mine", 2uL, direction = "sent"),
                    message("incoming", 3uL),
                    message("deleted", 4uL, deleted = true),
                    message("invalidated", 5uL, invalidationStatus = "replaced"),
                )

        assertEquals(
            listOf("incoming"),
            conversationLiveIncomingAutoReadRows(afterOpen, cursor) { it.record.direction == "sent" }
                .map { it.record.messageIdHex },
        )
    }

    /** Nothing arrives while the reader watches, so no live session may start. */
    @Test
    fun liveIncomingRowsStayEmptyForAnUnchangedOpenConversation() {
        val open = listOf(message("one", 1uL), message("two", 2uL))

        assertEquals(
            emptyList<TimelineMessage>(),
            conversationLiveIncomingAutoReadRows(open, conversationAutoReadCursor(open)) { false },
        )
    }

    /** Builds a received message with the given id and timeline order. */
    private fun message(
        id: String,
        timelineOrder: ULong,
        direction: String = "received",
        deleted: Boolean = false,
        invalidationStatus: String? = null,
    ): TimelineMessage =
        TimelineMessage(
            id = "msg:$id",
            record =
                AppMessageRecordFfi(
                    invalidated = false,
                    messageIdHex = id,
                    direction = direction,
                    groupIdHex = "group",
                    sender = if (direction == "sent") "me" else "alice",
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
            status = if (direction == "sent") MessageStatus.Sent else MessageStatus.Received,
            timelineOrder = timelineOrder,
        ).let { base ->
            if (!deleted && invalidationStatus == null) {
                base
            } else {
                // The projection is what the paint layer reads for deletion and invalidation.
                base.copy(
                    projected =
                        requireNotNull(projectedTimelineMessage(base.record).projected).copy(
                            deleted = deleted,
                            invalidationStatus = invalidationStatus,
                        ),
                )
            }
        }
}
