package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.ui.conversation.media.MessageAttachmentSaveSummary
import dev.ipf.whitenoise.android.ui.conversation.media.aggregateMessageAttachmentSaveSummaries
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSaveOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class BatchAttachmentSaveSelectionTest {
    @Test
    fun batchSaveAggregatesPartialSuccessAcrossTwoMessages() {
        val failure = java.io.IOException("first failure")
        val summary =
            aggregateMessageAttachmentSaveSummaries(
                listOf(
                    MessageAttachmentSaveSummary(savedCount = 2, totalCount = 2),
                    MessageAttachmentSaveSummary(savedCount = 0, totalCount = 1, firstFailure = failure),
                ),
            )

        assertEquals(2, summary.savedCount)
        assertEquals(3, summary.totalCount)
        assertEquals(MessageAttachmentSaveOutcome.Partial, summary.outcome)
        assertSame(failure, summary.firstFailure)
    }
}
