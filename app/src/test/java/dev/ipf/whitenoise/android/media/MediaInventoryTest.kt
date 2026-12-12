package dev.ipf.whitenoise.android.media

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.ui.MARKDOWN_MAX_CONTAINER_SIBLINGS
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdEmph
import dev.ipf.whitenoise.android.ui.mdLink
import dev.ipf.whitenoise.android.ui.mdParagraph
import dev.ipf.whitenoise.android.ui.mdParagraphDoc
import dev.ipf.whitenoise.android.ui.mdQuote
import dev.ipf.whitenoise.android.ui.mdText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MediaInventoryTest {
    @Before
    fun setUp() {
        MediaInventory.clear()
    }

    @Test
    fun classifiesAttachmentsByMimeIntoTypedBuckets() {
        val projectedMedia =
            mapOf(
                "m1" to listOf(attachment("image/jpeg", "photo.jpg")),
                "m2" to listOf(attachment("video/mp4", "clip.mp4")),
                "m3" to listOf(attachment("audio/mp4", "voice.m4a")),
                "m4" to listOf(attachment("application/pdf", "doc.pdf")),
            )
        val inventory =
            MediaInventory.build(
                records = projectedMedia.keys.map(::record),
                projectedMediaByMessageId = projectedMedia,
            )
        assertEquals(listOf("m1"), inventory.images.map { it.messageIdHex })
        assertEquals(listOf("m2"), inventory.videos.map { it.messageIdHex })
        assertEquals(listOf("m3"), inventory.voice.map { it.messageIdHex })
        assertEquals(listOf("m4"), inventory.files.map { it.messageIdHex })
        assertTrue(inventory.urls.isEmpty())
    }

    @Test
    fun albumMessageWithMultipleImetaTagsCountsEachAttachment() {
        val projectedMedia = listOf(attachment("image/png", "a.png"), attachment("image/png", "b.png"))
        val inventory =
            MediaInventory.build(
                records = listOf(record(id = "album")),
                projectedMediaByMessageId = mapOf("album" to projectedMedia),
            )
        assertEquals(2, inventory.images.size)
        assertTrue(inventory.images.all { it.source is MediaInventory.Source.Attachment })
    }

    @Test
    fun authoritativeEmptyProjectionEmitsNothingDespiteMediaTags() {
        // An id present in the projection map with an empty list is
        // authoritative — the record's compatibility tags must not be parsed.
        val tagged =
            record(id = "m").copy(
                tags = listOf(MessageTagFfi(listOf("imeta", "url https://media.example/a.png", "m image/png"))),
            )
        val inventory =
            MediaInventory.build(
                records = listOf(tagged),
                projectedMediaByMessageId = mapOf("m" to emptyList()),
            )
        assertTrue(inventory.isEmpty)
    }

    @Test
    fun bodyHttpLinkBecomesAUrlEntry() {
        val inventory = MediaInventory.build(listOf(record(id = "m", body = link("https://example.com/article"))))
        assertEquals(listOf("https://example.com/article"), inventory.urls.map { it.url })
        assertTrue(inventory.images.isEmpty())
    }

    @Test
    fun urlOnlyExtractionReturnsLinksWithoutMediaBuckets() {
        val urls =
            MediaInventory.urls(
                listOf(
                    record(
                        id = "m",
                        attachments = listOf(attachment("image/png", "a.png")),
                        body = link("https://example.com/article"),
                    ),
                ),
            )
        assertEquals(listOf("https://example.com/article"), urls.map { it.url })
    }

    @Test
    fun urlExtractionStopsAtInlineBreadthCap() {
        val inlines =
            List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { mdText("") } + mdLink("https://example.com/never", "never")
        assertTrue(MediaInventory.urls(listOf(record(id = "m", body = mdDoc(mdParagraph(inlines))))).isEmpty())
    }

    @Test
    fun bodyImageUrlIsClassifiedAsImageNotUrl() {
        // A bare image link counts as an image (LinkedUrl source) and is kept out
        // of the URLs bucket so the same link isn't shown twice.
        val url = "https://cdn.example.com/cat.JPG?w=200"
        val inventory = MediaInventory.build(listOf(record(id = "m", body = link(url))))
        assertTrue(inventory.urls.isEmpty())
        assertEquals(1, inventory.images.size)
        assertEquals(MediaInventory.Source.LinkedUrl(url), inventory.images.single().source)
    }

    @Test
    fun cleartextBodyImageUrlStaysPlainUrl() {
        val inventory = MediaInventory.build(listOf(record(id = "m", body = link("http://cdn.example.com/cat.JPG"))))
        assertTrue(inventory.images.isEmpty())
        assertEquals(listOf("http://cdn.example.com/cat.JPG"), inventory.urls.map { it.url })
    }

    @Test
    fun imageExtensionInQueryOnlyIsAUrlNotAnImage() {
        // The image extension is in the query, not the path — it's a normal link
        // and must stay in the URLs bucket, not be misread as an image.
        val url = "https://example.com/article?file=cat.jpg"
        val inventory = MediaInventory.build(listOf(record(id = "m", body = link(url))))
        assertTrue(inventory.images.isEmpty())
        assertEquals(listOf(url), inventory.urls.map { it.url })
    }

    @Test
    fun nonHttpLinksAreIgnored() {
        val inventory = MediaInventory.build(listOf(record(id = "m", body = link("mailto:someone@example.com"))))
        assertTrue(inventory.isEmpty)
    }

    @Test
    fun plainTextMessageProducesEmptyInventory() {
        val inventory = MediaInventory.build(listOf(record(id = "m", body = mdParagraphDoc("just a normal message"))))
        assertTrue(inventory.isEmpty)
    }

    @Test
    fun preservesTimelineOrderAcrossRecords() {
        val projectedMedia =
            mapOf(
                "first" to listOf(attachment("image/jpeg", "1.jpg")),
                "second" to listOf(attachment("image/jpeg", "2.jpg")),
            )
        val inventory =
            MediaInventory.build(
                records = listOf(record(id = "first"), record(id = "second")),
                projectedMediaByMessageId = projectedMedia,
            )
        assertEquals(listOf("first", "second"), inventory.images.map { it.messageIdHex })
    }

    @Test
    fun mediaInventoryClearDropsCachedRecordEntries() {
        val first = MediaInventory.build(listOf(record(id = "m", body = link("https://example.com/one"))))
        MediaInventory.clear()
        val second = MediaInventory.build(listOf(record(id = "m", body = link("https://example.com/two"))))
        assertEquals(listOf("https://example.com/one"), first.urls.map { it.url })
        assertEquals(listOf("https://example.com/two"), second.urls.map { it.url })
    }

    @Test
    fun deeplyNestedBlockQuotesDoNotOverflowTheStack() {
        var block: MarkdownBlockFfi = mdParagraph()
        repeat(10_000) { block = mdQuote(block) }
        val inventory = MediaInventory.build(listOf(record(id = "deep-quotes", body = mdDoc(block))))
        assertTrue(inventory.urls.isEmpty())
    }

    @Test
    fun deeplyNestedInlineEmphasisDoesNotOverflowTheStack() {
        var inline: MarkdownInlineFfi = mdText("x")
        repeat(10_000) { inline = mdEmph(inline) }
        val inventory = MediaInventory.build(listOf(record(id = "deep-emph", body = mdParagraphDoc(inline))))
        assertTrue(inventory.urls.isEmpty())
    }

    private fun attachment(
        mime: String,
        fileName: String,
    ) = StateRecords.attachmentReference(
        fileName = fileName,
        mediaType = mime,
        locators = listOf(MediaLocatorFfi(kind = "blossom-v1", value = "https://blossom.example.com/$fileName")),
        sourceEpoch = 0uL,
    )

    private fun link(url: String) = mdParagraphDoc(mdLink(url))

    /** Builds an incoming message record with the given attachments and body. */
    private fun record(
        id: String,
        attachments: List<MediaAttachmentReferenceFfi> = emptyList(),
        body: MarkdownDocumentFfi = mdParagraphDoc(""),
    ) = StateRecords.messageRecord(
        messageIdHex = id,
        direction = "incoming",
        sender = "sender-$id",
        plaintext = "",
        contentTokens = body,
        sourceEpoch = attachments.firstOrNull()?.sourceEpoch,
        recordedAt = 0uL,
        receivedAt = 0uL,
    )
}
