package dev.ipf.whitenoise.android.media.pdf

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.util.zip.DeflaterOutputStream

/**
 * Metadata stored where the cleaner used to look past it (#4344): structure the strict parser cannot read, untyped
 * photos and XMP streams, and document-information values that are not plain strings. Each is either cleaned and
 * re-inspects clean, or refused with its bytes unchanged.
 */
@RunWith(RobolectricTestRunner::class)
class PdfMetadataHiddenStructureTest {
    @Test
    fun aTrailerThatDoesNotReadIsRefused() {
        listOf("/X${"a".repeat(130)} true", "/App#zzName true").forEach { unreadable ->
            assertRefusedUnchanged(
                pdf(
                    "1 0 obj << /Type /Catalog >> endobj",
                    "3 0 obj << /Title (Hidden Title) >> endobj",
                    trailer = "<< /Root 1 0 R /Info 3 0 R $unreadable >>",
                ),
                "Hidden Title",
            )
        }
    }

    @Test
    fun aCrossReferenceStreamThatDoesNotReadIsRefused() {
        val head =
            "1 0 obj << /Type /Catalog >> endobj\n3 0 obj << /Title (Hidden Title) >> endobj\n" +
                "9 0 obj << /Type /XRef /Size 10 /W [1 2 1] /Root 1 0 R /Info 3 0 R /X${"a".repeat(130)} 1 /Length 0 >>"
        assertRefusedUnchanged(document(head, ByteArray(0)), "Hidden Title")
    }

    @Test
    fun aStreamWhoseDictionaryDoesNotReadIsRefused() {
        val xmp = flate(xmpPacket("Hidden Creator"))
        val head =
            "1 0 obj << /Type /Catalog /Metadata 4 0 R >> endobj\n" +
                "4 0 obj << /Type /Metadata /Subtype /XML /Filter /FlateDecode /Length ${xmp.size} /Bad#zz 1 >>"
        assertRefusedUnchanged(document(head, xmp), "Hidden Creator")
    }

    @Test
    fun anObjectNumberBeyondTheReadableRangeIsRefused() {
        val xmp = flate(xmpPacket("Hidden Creator"))
        val head =
            "1 0 obj << /Type /Catalog >> endobj\n" +
                "99999999999 0 obj << /Type /Metadata /Subtype /XML /Filter /FlateDecode /Length ${xmp.size} >>"
        assertRefusedUnchanged(document(head, xmp), "Hidden Creator")
    }

    /** A page thumbnail is a JPEG stream that usually names no `/Subtype /Image`; its camera data still goes. */
    @Test
    fun aThumbnailWithoutAnImageSubtypeLosesItsCameraData() {
        val jpeg =
            byteArrayOf(0xFF.toByte(), 0xD8.toByte()) +
                segment(0xE1, "Exif\u0000\u0000Hidden Camera".latin1()) +
                segment(0xDA, byteArrayOf(1, 1, 0, 0, 0x3F, 0)) +
                byteArrayOf(0x12, 0x34, 0xFF.toByte(), 0xD9.toByte())
        val head =
            "1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj\n" +
                "2 0 obj << /Type /Pages /Kids [3 0 R] /Count 1 >> endobj\n" +
                "3 0 obj << /Type /Page /Parent 2 0 R /MediaBox [0 0 1 1] /Thumb 4 0 R >> endobj\n" +
                "4 0 obj << /Width 1 /Height 1 /BitsPerComponent 8 /ColorSpace /DeviceGray /Filter /DCTDecode " +
                "/Length ${jpeg.size} >>"
        assertScrubbedClean(document(head, jpeg), "Hidden Camera")
    }

    /** Whatever a stream a `/Metadata` entry names declares, and however its packet is written, it is XMP. */
    @Test
    fun aStreamNamedAsMetadataIsCleanedWhateverItDeclares() {
        val packet = xmpPacket("Hidden Creator")
        val bare = packet.substringAfter("?>\n").substringBefore("<?xpacket end")
        listOf(
            "/Filter /FlateDecode" to flate(packet),
            "" to packet.toByteArray(Charsets.UTF_16BE),
            "" to bare.latin1(),
        ).forEach { (filter, data) ->
            val head = "1 0 obj << /Type /Catalog /Metadata 4 0 R >> endobj\n4 0 obj << $filter /Length ${data.size} >>"
            assertScrubbedClean(document(head, data), "Hidden Creator")
        }
        val hex = packet.latin1().joinToString("") { "%02x".format(it) }.latin1()
        val head = "1 0 obj << /Type /Catalog /Metadata 4 0 R >> endobj\n4 0 obj << /Filter /AHx /Length ${hex.size} >>"
        val source = document(head, hex)
        val bytes = source.copyOf()
        assertEquals(PdfMetadataResult.Refused(PdfMetadataRefusal.Unsupported), PdfMetadataScrubber.scrub(bytes))
        assertArrayEquals(source, bytes)
    }

    /**
     * An incremental update that reuses an old metadata stream's number for page content leaves the role of that
     * number ambiguous; overwriting the page with XMP would damage it, so the file is refused.
     */
    @Test
    fun aMetadataNumberReusedForPageContentIsRefused() {
        val xmp = xmpPacket("Hidden Creator")
        val content = "BT /F1 12 Tf 72 720 Td (Visible page text) Tj ET"
        val source =
            (
                "%PDF-1.7\n1 0 obj << /Type /Catalog /Pages 2 0 R /Metadata 4 0 R >> endobj\n" +
                    "4 0 obj << /Type /Metadata /Subtype /XML /Length ${xmp.length} >> " +
                    "stream\n$xmp\nendstream endobj\n" +
                    "trailer << /Root 1 0 R >>\n%%EOF\n" +
                    "1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj\n" +
                    "5 0 obj << /Type /Page /Parent 2 0 R /Contents 4 0 R >> endobj\n" +
                    "4 0 obj << /Length ${content.length} >> stream\n$content\nendstream endobj\n" +
                    "trailer << /Root 1 0 R >>\n%%EOF\n"
            ).latin1()

        assertRefusedUnchanged(source, "Hidden Creator")
    }

    /** An object that names a `/Metadata` stream but does not read could hide an untyped, compressed XMP packet. */
    @Test
    fun anUnreadableOwnerOfAnUntypedMetadataStreamIsRefused() {
        val xmp = flate(xmpPacket("Hidden Creator"))
        val stream = "4 0 obj << /Filter /FlateDecode /Length ${xmp.size} >>"
        assertRefusedUnchanged(
            document("1 0 obj << /Type /Catalog /Metadata 4 0 R /Bad#zz 1 >> endobj\n$stream", xmp),
            "Hidden Creator",
        )
        val packed = "1 0 << /Type /Catalog /Metadata 4 0 R /Bad#zz 1 >>"
        val objectStream =
            "5 0 obj << /Type /ObjStm /N 1 /First 4 /Length ${packed.length} >> stream\n$packed\nendstream endobj"
        assertRefusedUnchanged(document("$objectStream\n$stream", xmp), "Hidden Creator")
    }

    /** A document-information value stored as an indirect array or dictionary loses every string inside it. */
    @Test
    fun anIndirectArrayOrDictionaryValueIsEmptied() {
        assertScrubbedClean(
            pdf(
                "1 0 obj << /Type /Catalog >> endobj",
                "3 0 obj << /Author 5 0 R /Keywords 6 0 R >> endobj",
                "5 0 obj [(Hidden Author) 7 0 R] endobj",
                "6 0 obj << /First (Hidden Keyword) /More [(Hidden Tag)] >> endobj",
                "7 0 obj (Hidden Coauthor) endobj",
                trailer = "<< /Root 1 0 R /Info 3 0 R >>",
            ),
            "Hidden Author",
            "Hidden Keyword",
            "Hidden Tag",
            "Hidden Coauthor",
        )
    }

    /** A value written as a name, directly or through a reference, is emptied in place; `/Trapped` stays. */
    @Test
    fun aNameValueIsEmptiedButTheTrappedStateIsKept() {
        val named =
            pdf(
                "1 0 obj << /Type /Catalog >> endobj",
                "3 0 obj << /Author /HiddenAuthor /Custom [ /HiddenTag ] /Producer 4 0 R /Trapped /False >> endobj",
                "4 0 obj /HiddenProducer endobj",
                trailer = "<< /Root 1 0 R /Info 3 0 R >>",
            )
        assertScrubbedClean(named, "HiddenAuthor", "HiddenTag", "HiddenProducer")
        assertTrue(named.text().contains("/Trapped /False"))
        val lowercase =
            pdf(
                "1 0 obj << /Type /Catalog >> endobj",
                "3 0 obj << /Author (Hidden Author) /Trapped /false >> endobj",
                trailer = "<< /Root 1 0 R /Info 3 0 R >>",
            )
        assertScrubbedClean(lowercase, "Hidden Author")
        assertTrue(lowercase.text().contains("/Trapped /false"))
    }

    private fun assertRefusedUnchanged(
        source: ByteArray,
        marker: String,
    ) {
        assertTrue("precondition: $marker", pdfSearchableText(source).contains(marker))
        val bytes = source.copyOf()

        assertEquals(PdfMetadataResult.Refused(PdfMetadataRefusal.Unsupported), PdfMetadataScrubber.scrub(bytes))
        assertArrayEquals(source, bytes)
    }

    private fun assertScrubbedClean(
        bytes: ByteArray,
        vararg markers: String,
    ) {
        markers.forEach { assertTrue("precondition: $it", searchable(bytes).contains(it)) }
        val size = bytes.size

        val result = PdfMetadataScrubber.scrub(bytes)

        assertTrue("$result", result is PdfMetadataResult.Scrubbed)
        assertEquals(size, bytes.size)
        markers.forEach { assertFalse(it, searchable(bytes).contains(it)) }
        assertEquals(PdfMetadataResult.Clean, PdfMetadataScrubber.inspect(bytes))
    }

    /** Raw, inflated and UTF-16 text, so a marker cannot hide behind its encoding. */
    private fun searchable(bytes: ByteArray): String {
        val text = pdfSearchableText(bytes)
        return text + "\n" + text.replace("\u0000", "")
    }

    private fun xmpPacket(creator: String): String =
        "<?xpacket begin=\"﻿\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n" +
            "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">" +
            "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
            "<rdf:Description xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:xmp=\"http://ns.adobe.com/xap/1.0/\" dc:creator=\"$creator\" " +
            "xmp:CreatorTool=\"Example Writer 12.4 for Desktop\" xmp:CreateDate=\"2024-05-06T10:11:12+02:00\"/>" +
            "</rdf:RDF></x:xmpmeta>\n" + " ".repeat(64) + "\n<?xpacket end=\"w\"?>"

    private fun flate(text: String): ByteArray {
        val out = ByteArrayOutputStream()
        DeflaterOutputStream(out).use { it.write(text.latin1()) }
        return out.toByteArray()
    }

    private fun document(
        head: String,
        data: ByteArray,
    ): ByteArray = "%PDF-1.7\n$head stream\n".latin1() + data + "\nendstream endobj\n%%EOF\n".latin1()

    private fun pdf(
        vararg objects: String,
        trailer: String,
    ): ByteArray = ("%PDF-1.7\n" + objects.joinToString("\n") + "\ntrailer $trailer\n%%EOF\n").latin1()

    private fun segment(
        marker: Int,
        payload: ByteArray,
    ): ByteArray {
        val length = payload.size + 2
        return byteArrayOf(0xFF.toByte(), marker.toByte(), (length shr 8).toByte(), length.toByte()) + payload
    }

    private fun String.latin1() = toByteArray(Charsets.ISO_8859_1)

    private fun ByteArray.text() = String(this, Charsets.ISO_8859_1)
}
