package dev.ipf.whitenoise.android.audio.tts

import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.ui.conversation.messages.messageSpeakableProjection
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdEmph
import dev.ipf.whitenoise.android.ui.mdParagraphDoc
import dev.ipf.whitenoise.android.ui.mdStrong
import dev.ipf.whitenoise.android.ui.mdText
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class TtsSpeakableProjectionContractTest {
    @Test
    fun editedPlainMessageUiProjectionMatchesTtsQueue() =
        runTest {
            val emptyDocument = mdDoc()
            val record = message(plaintext = "Original hello", contentTokens = emptyDocument)
            val editedText = "Edited plain hello"

            val ttsEntry =
                projectTtsSpeakableEntry(
                    message = record,
                    editedText = editedText,
                    senderDisplayName = "Alice",
                    parseMarkdown = { emptyDocument },
                )!!
            val uiProjection =
                messageSpeakableProjection(
                    bodyText = editedText,
                    document = emptyDocument,
                    mentionDisplayName = null,
                )!!

            assertEquals(ttsEntry.projectionId, uiProjection.projectionId)
            assertEquals(ttsEntry.text, uiProjection.text)
        }

    @Test
    fun editedMarkdownMessageUiProjectionMatchesTtsQueue() =
        runTest {
            val originalDocument = mdParagraphDoc(mdText("Original "), mdStrong("value"))
            val editedDocument = mdParagraphDoc(mdText("Edited "), mdEmph("value"))
            val record = message(plaintext = "Original **value**", contentTokens = originalDocument)
            val editedText = "Edited *value*"

            val ttsEntry =
                projectTtsSpeakableEntry(
                    message = record,
                    editedText = editedText,
                    senderDisplayName = "Alice",
                    parseMarkdown = { editedDocument },
                )!!
            val uiProjection =
                messageSpeakableProjection(
                    bodyText = editedText,
                    document = editedDocument,
                    mentionDisplayName = null,
                )!!

            assertEquals(ttsEntry.projectionId, uiProjection.projectionId)
            assertEquals(ttsEntry.text, uiProjection.text)
            assertNotEquals(originalDocument, editedDocument)
        }

    @Test
    fun editedMarkdownMessageLegacyUiProjectionDoesNotMatchTtsQueue() =
        runTest {
            val originalDocument = mdParagraphDoc(mdText("Original "), mdStrong("value"))
            val editedDocument = mdParagraphDoc(mdText("Edited "), mdEmph("value"))
            val record = message(plaintext = "Original **value**", contentTokens = originalDocument)
            val editedText = "Edited *value*"

            val ttsEntry =
                projectTtsSpeakableEntry(
                    message = record,
                    editedText = editedText,
                    senderDisplayName = "Alice",
                    parseMarkdown = { editedDocument },
                )!!
            val legacyUiProjection =
                messageSpeakableProjection(
                    bodyText = editedText,
                    document = mdDoc(),
                    mentionDisplayName = null,
                )

            assertNotNull(legacyUiProjection)
            assertNotEquals(ttsEntry.projectionId, legacyUiProjection!!.projectionId)
        }

    /** Builds a received kind-9 message record with the given text and markdown tokens. */
    private fun message(
        plaintext: String,
        contentTokens: MarkdownDocumentFfi,
    ) = StateRecords.messageRecord(
        messageIdHex = "message",
        sender = "alice",
        plaintext = plaintext,
        contentTokens = contentTokens,
    )
}
