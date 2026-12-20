package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.TimelineReplyPreviewFfi
import dev.ipf.whitenoise.android.core.MessageAttachments
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineRecordRenderEqualityTest {
    /** A peer receipt can settle delivery without changing the source event or message content. */
    @Test
    fun recipientConfirmationInvalidatesRenderedRecord() {
        val pending = record().copy(sourceMessageIdHex = null, direction = "sent")
        assertFalse(timelineRecordsRenderEqual(pending, pending.copy(recipientConfirmed = true)))
    }

    /** Correlation arriving after the body must trigger exact optimistic reconciliation. */
    @Test
    fun callerTokenChangeInvalidatesRenderedRecord() {
        assertFalse(timelineRecordsRenderEqual(record(), record().copy(clientToken = "logical-send")))
    }

    @Test
    fun typedMediaChangeInvalidatesRenderedRecord() {
        val withoutMedia = record()
        val withMedia = record().copy(media = MessageAttachments.acceptedOutcomes(listOf(reference())))
        assertFalse(timelineRecordsRenderEqual(withoutMedia, withMedia))
    }

    @Test
    fun observationTimestampChangeDoesNotInvalidateRenderedRecord() {
        val first = record()
        val laterObservation = record().copy(timelineAt = 99uL, receivedAt = 100uL)
        assertTrue(timelineRecordsRenderEqual(first, laterObservation))
    }

    @Test
    fun markdownHydrationInvalidatesRenderedRecord() {
        val withoutTokens = record()
        val withTokens =
            record().copy(
                contentTokens =
                    stateBMarkdown().copy(
                        blocks =
                            listOf(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("caption")))),
                        blankLinesBefore = byteArrayOf(0),
                    ),
            )
        assertFalse(timelineRecordsRenderEqual(withoutTokens, withTokens))
    }

    @Test
    fun authoritativeRetentionProjectionInvalidatesRenderedRecord() {
        val waiting = record()
        val running = record().copy(retentionSeconds = 60uL, retentionExpiresAt = 120uL)
        assertFalse(timelineRecordsRenderEqual(waiting, running))
    }

    /** A re-read of an unchanged reply decodes new Markdown arrays and must not count as a change. */
    @Test
    fun rereadReplyPreviewDoesNotInvalidateRenderedRecord() {
        val first = record().copy(replyToMessageIdHex = "quoted", replyPreview = replyPreview("quoted text"))
        val reread = record().copy(replyToMessageIdHex = "quoted", replyPreview = replyPreview("quoted text"))
        assertTrue(timelineRecordsRenderEqual(first, reread))
    }

    /** Edited, deleted or removed quoted replies still re-project the bubble. */
    @Test
    fun changedReplyPreviewInvalidatesRenderedRecord() {
        val first = record().copy(replyToMessageIdHex = "quoted", replyPreview = replyPreview("quoted text"))
        val edited = record().copy(replyToMessageIdHex = "quoted", replyPreview = replyPreview("edited text"))
        val deleted = first.copy(replyPreview = replyPreview("quoted text").copy(deleted = true))
        assertFalse(timelineRecordsRenderEqual(first, edited))
        assertFalse(timelineRecordsRenderEqual(first, deleted))
        assertFalse(timelineRecordsRenderEqual(first, first.copy(replyPreview = null)))
    }

    /** Lists, quotes and details carry their own blank-line arrays, which a re-read also decodes anew. */
    @Test
    fun rereadNestedMarkdownDoesNotInvalidateRenderedRecord() {
        val first = record().copy(contentTokens = stateBNestedMarkdown())
        assertTrue(timelineRecordsRenderEqual(first, record().copy(contentTokens = stateBNestedMarkdown())))
        val changedGap = record().copy(contentTokens = stateBNestedMarkdown(quoteGap = 1))
        assertFalse(timelineRecordsRenderEqual(first, changedGap))
    }

    /** Builds the baseline timeline record compared in the render-equality checks. */
    private fun record() =
        stateBTimelineRecord().copy(
            messageIdHex = "message",
            sourceMessageIdHex = "source",
            groupIdHex = "group",
            sender = "alice",
            plaintext = "caption",
            receivedAt = 2uL,
        )

    /** Builds a quoted reply whose nested Markdown is freshly allocated on every call. */
    private fun replyPreview(text: String) =
        TimelineReplyPreviewFfi(
            messageIdHex = "quoted",
            replyToMessageIdHex = null,
            sender = "bob",
            plaintext = text,
            contentTokens = stateBNestedMarkdown(text),
            kind = 9uL,
            sticker = null,
            mediaJson = null,
            media = emptyList(),
            deleted = false,
            deletionSource = DeletionSourceFfi.UNKNOWN,
            invalidationStatus = null,
            thread = null,
            retentionSeconds = null,
            retentionExpiresAt = null,
        )

    private fun reference() =
        MediaAttachmentReferenceFfi(
            locators = listOf(MediaLocatorFfi(kind = "blossom-v1", value = "https://media.example/blob")),
            ciphertextSha256 = "aa".repeat(32),
            plaintextSha256 = "bb".repeat(32),
            nonceHex = "cc".repeat(12),
            fileName = "photo.jpg",
            mediaType = "image/jpeg",
            version = EncryptedMediaVersionFfi.V1,
            sourceEpoch = 5uL,
            dim = null,
            thumbhash = null,
        )
}
