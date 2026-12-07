package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.motionOwnerSource
import dev.ipf.whitenoise.android.ui.conversation.media.MessageAttachmentSaveSummary
import dev.ipf.whitenoise.android.ui.conversation.media.aggregateMessageAttachmentSaveSummaries
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSaveOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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

    @Test
    fun batchSaveClearsSelectionWhenSaveStartsNotWhenAsyncWorkFinishes() {
        val saveHandler =
            conversationScreenSource()
                .substringAfter("onSaveSelection = {")
                .substringBefore("onReplySelection = {")

        val launchPattern =
            Regex(
                """batch\.attachmentSaveInFlight = true[\s\S]*""" +
                    """orderedBatchSelections\(batch\.selectedMessages\.values\)[\s\S]*""" +
                    """batch\.selectedMessages\.clear\(\)[\s\S]*appState\.launchMutation""",
            )
        assertTrue(
            "batch save must snapshot and clear selection before async attachment I/O",
            launchPattern.containsMatchIn(saveHandler),
        )
        assertFalse(
            "stale save completion must not clear a newer selection",
            Regex(
                """presentAttachmentSaveOutcome\([\s\S]*selectedMessages\.clear\(\)""",
            ).containsMatchIn(saveHandler),
        )
    }

    private fun conversationScreenSource(): String =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationScreen.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationScreen.kt"),
        ).first(File::exists).motionOwnerSource()
}
