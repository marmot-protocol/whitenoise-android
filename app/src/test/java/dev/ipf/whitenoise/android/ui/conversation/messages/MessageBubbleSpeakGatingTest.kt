package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.whitenoise.android.audio.tts.projectTtsSpeakableEntry
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.appMessageRecord
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.emptyMarkdownDocument
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageBubbleSpeakGatingTest {
    @Test
    fun captionlessAttachmentWithDisplayFilenameDoesNotOfferSpeakAloud() {
        val pdf =
            message(
                plaintext = "",
                tags = listOf(MessageTagFfi(listOf("imeta", "m application/pdf", "filename report.pdf"))),
            )
        assertTrue(
            "regression guard: bubble display fallback is nonblank while copy/TTS text is absent",
            MessageProjector.displayBody(pdf).isNotBlank(),
        )
        assertFalse(
            messageBubbleCanSpeak(
                record = pdf,
                editedText = null,
                deleted = false,
                invalidated = false,
                ttsCanOfferPlayback = true,
            ),
        )
    }

    @Test
    fun plainTextEditedTextAndCaptionsRemainSpeakableWhenEngineExists() {
        val text = message(plaintext = "hello")
        val captioned = message(plaintext = "caption", tags = listOf(MessageTagFfi(listOf("imeta", "m image/png"))))
        assertTrue(
            messageBubbleCanSpeak(
                text,
                editedText = null,
                deleted = false,
                invalidated = false,
                ttsCanOfferPlayback = true,
            ),
        )
        assertTrue(
            messageBubbleCanSpeak(
                text,
                editedText = "edited",
                deleted = false,
                invalidated = false,
                ttsCanOfferPlayback = true,
            ),
        )
        assertTrue(
            messageBubbleCanSpeak(
                captioned,
                editedText = null,
                deleted = false,
                invalidated = false,
                ttsCanOfferPlayback = true,
            ),
        )
    }

    @Test
    fun speakAloudRequiresUsableEngine() {
        val text = message(plaintext = "hello")
        assertFalse(
            messageBubbleCanSpeak(
                text,
                editedText = null,
                deleted = false,
                invalidated = false,
                ttsCanOfferPlayback = false,
            ),
        )
    }

    @Test
    fun speakFromHereSkipsCaptionlessAttachmentsAndContinuesWithText() =
        runTest {
            val emptyDocument = emptyMarkdownDocument()
            val captionlessPdf =
                message(
                    id = "pdf",
                    plaintext = "",
                    tags = listOf(MessageTagFfi(listOf("imeta", "m application/pdf", "filename report.pdf"))),
                )
            val text = message(id = "text", plaintext = "hello")

            val entries =
                ttsSpeakFromHereCandidates(
                    timeline = listOf(timelineMessage(captionlessPdf), timelineMessage(text)),
                    selected = captionlessPdf,
                ).mapNotNull { record ->
                    projectTtsSpeakableEntry(
                        message = record,
                        editedText = null,
                        senderDisplayName = "Alice",
                        parseMarkdown = { emptyDocument },
                    )
                }

            assertEquals(1, entries.size)
            assertEquals("text", entries.single().messageIdHex)
        }

    private fun timelineMessage(record: AppMessageRecordFfi) =
        dev.ipf.whitenoise.android.state.TimelineMessage(
            id = "msg:${record.messageIdHex}",
            record = record,
            status = dev.ipf.whitenoise.android.state.MessageStatus.Received,
        )

    private fun message(
        id: String = "message",
        plaintext: String,
        tags: List<MessageTagFfi> = emptyList(),
    ) = appMessageRecord(messageIdHex = id, groupIdHex = "group", sender = "alice", plaintext = plaintext, tags = tags)
}
