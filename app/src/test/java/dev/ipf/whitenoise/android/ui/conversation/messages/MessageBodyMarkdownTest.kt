package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.emptyMarkdownDocument
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.markdownDocumentOf
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageBodyMarkdownTest {
    @Test
    fun originalBodyUsesItsStoredDocument() {
        val stored = document("original")
        assertSame(
            stored,
            messageMarkdownDocumentForDisplayedBody(
                bodyText = "original",
                recordPlaintext = "original",
                storedDocument = stored,
                overrideDocument = null,
                deleted = false,
                persistedFailure = false,
            ),
        )
    }

    @Test
    fun editedBodyUsesOnlyItsParsedOverride() {
        val edited = document("edited")
        assertSame(
            edited,
            messageMarkdownDocumentForDisplayedBody(
                bodyText = "edited",
                recordPlaintext = "original",
                storedDocument = document("original"),
                overrideDocument = edited,
                deleted = false,
                persistedFailure = false,
            ),
        )
    }

    @Test
    fun editedBodyNeverReusesOriginalDocumentWhileItsParseIsPending() {
        assertNull(
            messageMarkdownDocumentForDisplayedBody(
                bodyText = "edited",
                recordPlaintext = "original",
                storedDocument = document("original"),
                overrideDocument = null,
                deleted = false,
                persistedFailure = false,
            ),
        )
    }

    @Test
    fun emptyEditedParseFallsBackToCurrentPlainBody() {
        assertNull(
            messageMarkdownDocumentForDisplayedBody(
                bodyText = "edited",
                recordPlaintext = "original",
                storedDocument = document("original"),
                overrideDocument = emptyMarkdownDocument(),
                deleted = false,
                persistedFailure = false,
            ),
        )
    }

    @Test
    fun tombstonesNeverExposeMessageMarkdown() {
        val stored = document("original")
        assertNull(
            messageMarkdownDocumentForDisplayedBody(
                bodyText = "deleted",
                recordPlaintext = "original",
                storedDocument = stored,
                overrideDocument = null,
                deleted = true,
                persistedFailure = false,
            ),
        )
        assertNull(
            messageMarkdownDocumentForDisplayedBody(
                bodyText = "failed",
                recordPlaintext = "original",
                storedDocument = stored,
                overrideDocument = null,
                deleted = false,
                persistedFailure = true,
            ),
        )
    }

    private fun document(text: String) =
        markdownDocumentOf(
            MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text(text))),
        )

    /** One plain paragraph split by soft breaks still qualifies as a single plain send paragraph. */
    @Test fun ordinaryParagraphWithLineBreaksHasOneRenderedTextLeaf() {
        assertTrue(
            isSinglePlainSendParagraph(
                inlineDocument(
                    listOf(
                        MarkdownInlineFfi.Text("First"),
                        MarkdownInlineFfi.SoftBreak,
                        MarkdownInlineFfi.Text("Second"),
                    ),
                ),
            ),
        )
    }

    /** Inline formatting or a second paragraph disqualifies the document from send motion. */
    @Test fun formattedAndMultipleParagraphsKeepDirectPresentation() {
        val strong = MarkdownInlineFfi.Strong(listOf(MarkdownInlineFfi.Text("Bold")))
        assertFalse(isSinglePlainSendParagraph(inlineDocument(listOf(strong))))
        val paragraph = MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("Text")))
        assertFalse(isSinglePlainSendParagraph(markdownDocumentOf(paragraph, paragraph)))
    }

    /** Truncation or leading blank lines disqualify an otherwise plain paragraph from send motion. */
    @Test fun truncatedAndLeadingBlankLineDocumentsKeepDirectPresentation() {
        val plain = inlineDocument(listOf(MarkdownInlineFfi.Text("Text")))
        assertFalse(isSinglePlainSendParagraph(plain.copy(truncated = true)))
        assertFalse(isSinglePlainSendParagraph(plain.copy(blankLinesBefore = byteArrayOf(1))))
    }

    private fun inlineDocument(inlines: List<MarkdownInlineFfi>): MarkdownDocumentFfi {
        val paragraph = MarkdownBlockFfi.Paragraph(inlines)
        return MarkdownDocumentFfi(blocks = listOf(paragraph), truncated = false, blankLinesBefore = ByteArray(0))
    }
}
