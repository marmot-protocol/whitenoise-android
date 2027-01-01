package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64
import java.util.concurrent.CancellationException

/** Pictures leave the text while the file streams past, and only the text counts against the text limit. */
class HtmlPictureLifterTest {
    @get:Rule val temporary = TemporaryFolder()

    private val payload = ByteArray(300) { it.toByte() }
    private val base64 = Base64.getEncoder().encodeToString(payload)

    // Its base64 text holds each of the characters that a page may escape.
    private val escapablePayload = byteArrayOf(-5, -17, -66, -1, -1, -1, 1)
    private val escapable = Base64.getEncoder().encodeToString(escapablePayload)

    /** Lifts the pictures out of [html] held in memory. */
    private fun lift(html: String) = memory(html.toByteArray()).liftPictures(ORIGIN)

    /** [bytes] as a file held in memory. */
    private fun memory(bytes: ByteArray) = HtmlReaderBytes.of(AttachmentPlaintext.Bytes(bytes))

    /** The text gets addresses, and each one leads back to the exact bytes. */
    @Test fun embeddedPicturesBecomeAddressesAndTheirBytesStayReadable() {
        val html =
            "<p>é data: image</p><img src=\"data:image/png;base64,$base64\" alt=a>" +
                "<img src='DATA:image/x-odd;charset=utf-8;BASE64,$base64'><img src=data:image/gif;base64,$base64>"
        val file = temporary.newFile().apply { writeText(html) }
        for (bytes in listOf(memory(html.toByteArray()), HtmlReaderBytes(file))) {
            val lifted = bytes.liftPictures(ORIGIN)
            assertEquals(
                "<p>é data: image</p><img src=\"$ORIGIN/0\" alt=a><img src='$ORIGIN/1'><img src=$ORIGIN/2>",
                lifted.text.decodeToString(),
            )
            assertEquals(3, lifted.pictures.size)
            for (picture in lifted.pictures) {
                assertEquals(payload.size.toLong(), picture.size)
                assertArrayEquals(payload, bytes.payload(picture))
            }
        }
    }

    /** Line breaks belong to a picture only where a browser would skip them. */
    @Test fun wrappedPayloadsAreLiftedOnlyInsideQuotes() {
        val wrapped = base64.chunked(76).joinToString("\r\n\t")
        val bytes = memory("<img src=\"data:image/png;base64,\r\n $wrapped\">".toByteArray())
        val lifted = bytes.liftPictures(ORIGIN)
        assertEquals("<img src=\"$ORIGIN/0\">", lifted.text.decodeToString())
        assertArrayEquals(payload, bytes.payload(lifted.pictures.single()))
        // Without quotes the first space ends the address, and the rest is an attribute of its own.
        val unquoted = lift("<img src=data:image/png;base64,AAAA\nalt=x>")
        assertEquals("<img src=$ORIGIN/0\nalt=x>", unquoted.text.decodeToString())
    }

    /** Only base64 pictures are lifted. */
    @Test fun otherAddressesStayInTheText() {
        for (html in listOf(
            "<img src='data:image/svg+xml,%3Csvg/%3E'>",
            "<img src='data:text/html;base64,AAAA'>",
            "<img src='&#100;ata:image/png;base64,AAAA'>",
            "<img src='data:image/png'>data:image/",
        )) {
            val lifted = lift(html)
            assertEquals(html, lifted.text.decodeToString())
            assertTrue(html, lifted.pictures.isEmpty())
        }
    }

    /** Templates, URLs and hand-written pages write the same picture in different ways. */
    @Test fun escapedAndSpacedPicturesAreReadExactly() {
        for ((plus, slash, equals) in listOf(
            Triple("&#x2B;", "&#x2F;", "&#x3D;"),
            Triple("&#x2b;", "&#x2f;", "&#x3d;"),
            Triple("&#43;", "&#47;", "&#61;"),
            Triple("%2B", "%2F", "%3D"),
            Triple("%2b", "/", "="),
        )) {
            val escape = { text: String -> text.replace("+", plus).replace("/", slash).replace("=", equals) }
            val escaped = escape(escapable)
            val spaced = escape(escapable.chunked(5).joinToString(" "))
            for (type in listOf("data:image/png;base64,", "data:image${slash}png;base64,")) {
                assertRead("<img src=\"", "$type$escaped", "\">")
                assertRead("<img src=", "$type$escaped", " alt=x>")
            }
            assertRead("<img src=' \n", "data:image/png;base64, $spaced ", "'>")
        }
    }

    /** Line breaks written as escapes are skipped like typed ones, and do not count as part of the picture. */
    @Test fun escapedLineBreaksAreSkipped() {
        val spaces = listOf("&#10;", "&#13;&#10;", "&#xA;", "&#x0D;&#x0A;", "&#9;", "&#x20;", "%0A", "%0d%0a", "%20")
        for (space in spaces) {
            val wrapped = base64.chunked(76).joinToString(space)
            for (quote in listOf("\"", "'", "")) {
                val bytes = memory("<img src=${quote}data:image/png;base64,$wrapped$quote>".toByteArray())
                val lifted = bytes.liftPictures(ORIGIN)
                assertEquals(space, "<img src=$quote$ORIGIN/0$quote>", lifted.text.decodeToString())
                val picture = lifted.pictures.single()
                assertEquals(space, payload.size.toLong(), picture.size)
                assertArrayEquals(space, payload, bytes.payload(picture))
            }
        }
    }

    /** A picture ends where a browser ends its address, however damaged it is, and nothing after that is lost. */
    @Test fun damagedPicturesLastUntilTheirAddressEnds() {
        val rest = "A".repeat(TEXT_ATTACHMENT_PREVIEW_MAX_BYTES + 1)
        for (damage in listOf("!", "&#x26;", "&!", "%zz", "#", ">", "<", ")")) {
            for (quote in listOf("\"", "'")) {
                val lifted = lift("<img alt=x src=${quote}data:image/png;base64,AA${damage}AA$rest$quote><p>Hi</p>")
                assertEquals(damage, "<img alt=x src=$quote$ORIGIN/0$quote><p>Hi</p>", lifted.text.decodeToString())
                assertTrue(damage, lifted.pictures.single().damaged)
            }
        }
        val unquoted = lift("<img src=data:image/png;base64,AA!AA$rest alt=x><p>Hi</p>")
        assertEquals("<img src=$ORIGIN/0 alt=x><p>Hi</p>", unquoted.text.decodeToString())
        val bytes = memory("<img src='data:image/png;base64,$base64!'>".toByteArray())
        assertEquals("never half a picture", null, bytes.payload(bytes.liftPictures(ORIGIN).pictures.single()))
        assertFalse(lift("<img src='data:image/png;base64,$base64'>").pictures.single().damaged)
    }

    /** What somebody wrote about picture addresses is not a picture. */
    @Test fun wordsAboutAddressesStayInTheText() {
        val address = "data:image/png;base64, then append the encoded bytes"
        for (html in listOf(
            "<p>Use \"$address\" to embed.</p>",
            "<p>Write src=\"$address\" or url($address) here, a < b.</p>",
            "<pre>&lt;img src=\"$address\"&gt;</pre>",
            "<!-- Use \"$address\" --><p>x</p>",
            "<!doctype html \"$address\"><?php \"$address\" ?></ \"$address\">",
            "<img alt=\"$address\" title='$address' aria-label = \"$address\">",
            "<a href='https://a.example' data-note=\"Use $address\">x</a>",
            "<a href=\"https://a.example/?u=data:image/png;base64,AAAA\">x</a>",
            "<a href=\"https://a.example/?css=url(data:image/png;base64,AAAA)\">x</a>",
            "<img src='https://a.example/a.png?css=url(data:image/png;base64,AAAA)'>",
            "<p style=\"background:url(https://a.example/?u=data:image/png;base64,AAAA)\">x</p>",
            "<textarea><img src=\"$address\"></textarea><title>url($address)</title>",
            "<script>const a = \"<img src='$address'>\"</script >$address",
            "<style>p::before{content:\"$address\"}</style><p>url('$address')</p>",
        )) {
            val lifted = lift("$html<img src='data:image/png;base64,$base64'>")
            assertEquals("$html<img src='$ORIGIN/0'>", lifted.text.decodeToString())
            assertEquals(payload.size.toLong(), lifted.pictures.single().size)
        }
    }

    /** A tag that ends in a space or `/` changes nothing about the next one, so its styles and scripts are known. */
    @Test fun aTagIsReadInFullAfterAnyOther() {
        val large = "A".repeat(TEXT_ATTACHMENT_PREVIEW_MAX_BYTES + 4)
        for (before in listOf("<meta charset='utf-8' />", "<br/>", "<br />", "<body class=a >", "</div >", "</p/>")) {
            val style = lift("$before<style>p{background:url(data:image/png;base64,$large)}</style>")
            assertEquals("$before<style>p{background:url($ORIGIN/0)}</style>", style.text.decodeToString())
            val script = "$before<script>for(var i=0;i<n;i++){load(\"/x?id=\"+i)}</script>"
            val lifted = lift("$script<img src='data:image/png;base64,$large'>")
            assertEquals("$script<img src='$ORIGIN/0'>", lifted.text.decodeToString())
        }
    }

    /** In a drawing an element may end in `/`, and a title may hold markup. Elsewhere a browser allows neither. */
    @Test fun emptyElementsOfADrawingHideNothing() {
        val address = "data:image/png;base64,AAAA"
        for (before in listOf(
            "<svg><title/></svg>",
            "<svg viewBox='0 0 1 1' ><style /><script/></svg>",
            "<math><svg/><title/></math>",
            "<svg><svg></svg><title/></svg>",
            "<svg><title>x</title></svg>",
            "<svg><title a=b/>",
        )) {
            assertEquals("$before<img src='$ORIGIN/0'>", lift("$before<img src='$address'>").text.decodeToString())
        }
        for (before in listOf("<title/>", "<svg/><title/>", "<svg></svg><title/>", "</svg><title/>")) {
            assertEquals("$before<img src='$address'>", lift("$before<img src='$address'>").text.decodeToString())
        }
    }

    /** Pictures are found however their tag is written, and with whatever stands before it. */
    @Test fun picturesAreFoundWhereverAnAddressMayStand() {
        val address = "data:image/png;base64,AAAA"
        for (before in listOf(
            "<IMG alt=\"a > b\" SRC = '",
            "<img alt=it's src=",
            "<img alt='\"' title=\"'>\"src=\"",
            "<img alt src=",
            "<br/><img/src=\"\n ",
            "<p>1 < 2 <3 <</p><img src='",
            "<!-- it's <a href=\"x --><img src='",
            "<!--><img src='",
            "<!-- a -- b > <img src='",
            "<!doctype html><?xml ?></ x><img src='",
            "<script>'<img src=\"'</script\n><img src='",
            "<style>/* < </styles> \"*/</STYLE><img src='",
            "<p style='background: URL( ",
            "<p style='color:red;background:url(\"",
            "<p style=\"background:url(&quot;",
            "<p style=background:url(&#39;",
            "<style>p{background:uurl('",
            "<svg><image xlink:href='",
        )) {
            // A quoted address in CSS lasts until its quote.
            val end = if ('(' in before) before.takeLast(1).filter { it in "'\"" } + ")" else ""
            val lifted = lift("$before$address$end")
            assertEquals("$before$ORIGIN/0$end", lifted.text.decodeToString())
            assertFalse(before, lifted.pictures.single().damaged)
        }
    }

    /** Taking a picture out leaves the styles, tags and comments around it whole. */
    @Test fun markupAroundPicturesIsKept() {
        val address = "data:image/png;base64,AAAA"
        for (html in listOf(
            "<style>p{background:url($address) red}b{background:url( '$address' )}</style><p>x</p>",
            "<p style=\"background:url(&quot;$address&quot;);color:red\">x</p>",
            "<p style=\"background:url('$address');color:red\">x</p>",
            "<style>p{background:url($address</style><p>x</p>",
            "<!--<img src='$address--><p>it's</p>",
        )) {
            assertEquals(html.replace(address, "$ORIGIN/0"), lift(html).text.decodeToString().replace("/1", "/0"))
        }
    }

    /** The file arrives in chunks that end anywhere. */
    @Test fun chunksMayEndInsideAPictureAddress() {
        val html = "<img src=' data:image/png;base64,${escapable.replace("+", "&#x2B;").replace("=", "%3D")}'>"
        val file = temporary.newFile()
        for (seam in 1 until html.length) {
            file.writeText(" ".repeat(DEFAULT_BUFFER_SIZE - seam) + html)
            val bytes = HtmlReaderBytes(file)
            val lifted = bytes.liftPictures(ORIGIN)
            assertEquals("$seam", "<img src=' $ORIGIN/0'>", lifted.text.decodeToString().trim())
            assertArrayEquals("$seam", escapablePayload, bytes.payload(lifted.pictures.single()))
        }
    }

    /** Lifts [address] from between [before] and [after] and reads the picture back. */
    private fun assertRead(
        before: String,
        address: String,
        after: String,
    ) {
        val bytes = memory("$before$address$after".toByteArray())
        val lifted = bytes.liftPictures(ORIGIN)
        assertEquals("$before$ORIGIN/0$after", lifted.text.decodeToString())
        assertEquals(escapablePayload.size.toLong(), lifted.pictures.single().size)
        assertArrayEquals(address, escapablePayload, bytes.payload(lifted.pictures.single()))
    }

    /** A cut-off file keeps its text. */
    @Test fun aFileThatEndsInsideAPictureStillOpens() {
        val lifted = lift("<p>Hi</p><img src=\"data:image/png;base64,AAAA")
        assertEquals("<p>Hi</p><img src=\"$ORIGIN/0", lifted.text.decodeToString())
    }

    /** The old reader refused this file, whose size is all pictures. */
    @Test fun aLargeFileOpensWhenItsSizeIsPictures() {
        val file = temporary.newFile()
        file.bufferedWriter().use { writer ->
            writer.write("<p>Album</p>")
            repeat(5) {
                writer.write("<img src='data:image/png;base64,")
                repeat(1024) { writer.write("A".repeat(4096)) }
                writer.write("'>")
            }
        }
        assertTrue(file.length() > 20L * 1024 * 1024)
        val lifted = HtmlReaderBytes(file).liftPictures(ORIGIN)
        assertEquals(5, lifted.pictures.size)
        assertTrue(lifted.text.size < 1024)
    }

    /** Pictures may fill a large file, but the text keeps its small limit. */
    @Test fun textAndFileLimitsHold() {
        val limit = 512 * 1024
        assertEquals("the text reader's own limit stays", limit, TEXT_ATTACHMENT_PREVIEW_MAX_BYTES)
        assertEquals(limit, lift("a".repeat(limit)).text.size)
        assertRefused { lift("a".repeat(limit + 1)) }
        assertRefused { lift("<img src='data:image/png;base64,$base64'>" + "a".repeat(limit)) }
        val file = temporary.newFile()
        file.outputStream().use { output ->
            output.write("<img src='data:image/png;base64,".toByteArray())
            repeat(33) { output.write(ByteArray(1024 * 1024) { 'A'.code.toByte() }) }
        }
        assertRefused { HtmlReaderBytes(file).liftPictures(ORIGIN) }
    }

    /** UTF-16 text is never searched, so its pictures count as text. */
    @Test fun utf16FilesKeepTheTextLimitInTotal() {
        val html = "<img src='data:image/png;base64,$base64'>"
        for (charset in listOf(Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            val small = "\uFEFF$html".toByteArray(charset)
            val lifted = memory(small).liftPictures(ORIGIN)
            assertArrayEquals(small, lifted.text)
            assertTrue(lifted.pictures.isEmpty())
            val large = "\uFEFF" + html + "A".repeat(TEXT_ATTACHMENT_PREVIEW_MAX_BYTES / 2)
            assertRefused { memory(large.toByteArray(charset)).liftPictures(ORIGIN) }
        }
    }

    /** An oversized picture is refused by its measured size. */
    @Test fun picturesPastTheirOwnLimitAreNeverRead() {
        val none = LiftedPicture(0, 4, HTML_PICTURE_MAX_BYTES + 1L)
        assertEquals(null, memory(ByteArray(4)).payload(none))
        assertEquals(null, memory(ByteArray(4)).payload(LiftedPicture(0, 13 * 1024 * 1024, 4)))
        assertEquals("a truncated file", null, HtmlReaderBytes(temporary.newFile()).payload(LiftedPicture(0, 4, 3)))
    }

    /** Closing the reader stops the reading of a large file. */
    @Test fun cancellationStopsTheStream() {
        val stopped = runCatching { memory(ByteArray(10)).liftPictures(ORIGIN) { throw CancellationException() } }
        assertTrue(stopped.exceptionOrNull() is CancellationException)
    }

    /** The address of a picture cannot be guessed or resolved. */
    @Test fun everyOpeningGetsAnotherOriginThatCannotExist() {
        val origins = List(20) { newHtmlPictureOrigin() }
        assertEquals(20, origins.toSet().size)
        assertTrue(origins.all { Regex("https://[0-9a-f]{32}\\.invalid").matches(it) })
    }

    /** The source view shows a short note in place of the data. */
    @Test fun sourceNamesThePictureInsteadOfItsData() {
        val lifted = lift("<img src='data:image/png;base64,$base64'><img src='https://a.example/1'>")
        assertEquals(
            "<img src='[300]'><img src='https://a.example/1'>",
            lifted.sourceText(lifted.text.decodeToString()) { "[$it]" },
        )
    }

    /** Expects [block] to refuse the file as too large. */
    private fun assertRefused(block: () -> Unit) {
        assertTrue(runCatching(block).exceptionOrNull() is AttachmentTooLargeToPresentException)
    }

    private companion object {
        const val ORIGIN = "https://0123456789abcdef0123456789abcdef.invalid"
    }
}
