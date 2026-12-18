package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.state.TimelineMessage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationBubbleSenderRunTest {
    @Test
    fun deletedAgentOperationFallbackKeepsSenderRunContinuous() {
        val message = timelineMessage(id = "message", kind = 9uL, recordedAt = 100uL)
        val operation = timelineMessage(id = "operation", kind = 1202uL, recordedAt = 101uL)

        assertTrue(
            conversationBubbleRowsShareSenderRun(
                first = message,
                second = operation,
                streamingDebugEnabled = false,
                deletedMessageIds = setOf(operation.record.messageIdHex),
            ),
        )
    }

    @Test
    fun dedicatedAgentOperationBreaksSenderRun() {
        val message = timelineMessage(id = "message", kind = 9uL, recordedAt = 100uL)
        val operation = timelineMessage(id = "operation", kind = 1202uL, recordedAt = 101uL)

        assertFalse(
            conversationBubbleRowsShareSenderRun(
                first = message,
                second = operation,
                streamingDebugEnabled = false,
                deletedMessageIds = emptySet(),
            ),
        )
    }

    private fun timelineMessage(
        id: String,
        kind: ULong,
        recordedAt: ULong,
    ): TimelineMessage =
        ConversationCoreRecords.receivedRow(
            id = id,
            plaintext = if (kind == 1202uL) "{\"text\":\"operation\"}" else "message",
            kind = kind,
            recordedAt = recordedAt,
            timelineOrder = recordedAt,
        )
}
