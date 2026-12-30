package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import dev.ipf.whitenoise.android.media.toByteArrayWithin
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile

/** The largest HTML file the reader opens. The text left after lifting pictures keeps the text reader's limit. */
internal const val HTML_READER_MAX_BYTES = 32 * 1024 * 1024

/** An open HTML file that is streamed, then read again only in the byte ranges of the pictures the page shows. */
internal class HtmlReaderBytes private constructor(
    private val memory: ByteArray?,
    private val file: File?,
) {
    constructor(file: File) : this(null, file)

    /** Streams the whole file into [output]. */
    fun copyTo(output: OutputStream) {
        if (memory != null) output.write(memory) else checkNotNull(file).inputStream().use { it.copyTo(output) }
    }

    /** The [length] bytes from [start], on their own. */
    fun range(
        start: Int,
        length: Int,
    ): ByteArray =
        memory?.copyOfRange(start, start + length)
            ?: RandomAccessFile(checkNotNull(file), "r").use { opened ->
                opened.seek(start.toLong())
                ByteArray(length).also(opened::readFully)
            }

    companion object {
        /** [source] must stay open for as long as the result is used. */
        fun of(source: AttachmentPlaintext): HtmlReaderBytes =
            if (source is AttachmentPlaintext.Lease) {
                HtmlReaderBytes(source.file)
            } else {
                HtmlReaderBytes(source.toByteArrayWithin(HTML_READER_MAX_BYTES.toLong()), null)
            }
    }
}

/** Where one embedded picture's base64 text sits in the file. [size] is its length once decoded, unless [damaged]. */
internal class LiftedPicture(
    val start: Int,
    val length: Int,
    val size: Long,
    val damaged: Boolean = false,
)

/** The file's text with every embedded picture replaced by the address `[origin]/<index in pictures>`. */
internal class LiftedHtml(
    val text: ByteArray,
    val origin: String,
    val pictures: List<LiftedPicture>,
)

/** Streams this file once, keeping only its text in memory. [cancellationCheck] runs before every chunk. */
internal fun HtmlReaderBytes.liftPictures(
    origin: String = newHtmlPictureOrigin(),
    cancellationCheck: () -> Unit = {},
): LiftedHtml = HtmlPictureLifter(origin, cancellationCheck).also(::copyTo).finish()

/**
 * Moves the payload of each `data:image/...;base64,` address out of the text while the file streams past, wherever
 * [HtmlAddressScanner] finds that an address may stand. Only the payload's place in the file is kept. It lasts until
 * the end of its attribute value or `url()`, and is damaged when anything but base64 stands in it. `+`, `/`, `=` and
 * spaces may be escaped as [base64Escapes] lists. UTF-16 text is never searched, so such a file keeps the text limit in
 * total.
 */
private class HtmlPictureLifter(
    private val origin: String,
    private val cancellationCheck: () -> Unit,
) : OutputStream() {
    private enum class State { TEXT, HEADER, PAYLOAD }

    private val pictures = mutableListOf<LiftedPicture>()
    private var text = ByteArray(INITIAL_TEXT)
    private var textSize = 0
    private var position = 0
    private var state = State.TEXT
    private var utf16 = false
    private var firstByte = 0

    // The address being matched: how much of the scheme, and where it began in the text.
    private val scanner = HtmlAddressScanner()
    private var matched = 0
    private var addressStart = 0

    private var payloadStart = 0
    private var payloadDigits = 0L
    private var damaged = false
    private var escape = ""

    /** Accepts one byte. */
    override fun write(b: Int) = accept(b and BYTE)

    /** Accepts one chunk, refusing it before any copy when it would pass the file limit. */
    override fun write(
        b: ByteArray,
        off: Int,
        len: Int,
    ) {
        cancellationCheck()
        // An in-memory file arrives as one chunk, so cancellation is also checked inside it.
        for (index in off until off + len) {
            if (index and CHECK_MASK == 0) cancellationCheck()
            accept(b[index].toInt() and BYTE)
        }
    }

    /** The text collected so far, closing an address the file ended in. */
    fun finish(): LiftedHtml {
        if (state == State.PAYLOAD) closePayload()
        return LiftedHtml(text.copyOf(textSize), origin, pictures)
    }

    /** Takes the next [byte] of the file, either into the text or as part of a picture that is only measured. */
    private fun accept(byte: Int) {
        if (position >= HTML_READER_MAX_BYTES) tooLarge(HTML_READER_MAX_BYTES)
        if (position == 0) firstByte = byte
        if (position == 1) utf16 = firstByte + byte == UTF16_BOM_SUM && firstByte >= UTF16_BOM_LOW
        if (state == State.PAYLOAD && !takesPayload(byte)) closePayload()
        if (state != State.PAYLOAD) {
            val opens = scanner.opens && !utf16
            scanner.accept(byte)
            append(byte)
            if (state == State.HEADER) readHeader(byte)
            if (state == State.TEXT) matchScheme(byte, opens)
        }
        position++
    }

    /** Follows an address header after [byte] was added to the text, up to its data or to where it stops being one. */
    private fun readHeader(byte: Int) {
        if (byte == ','.code && text.declaresBase64(addressStart + SCHEME.length, textSize)) {
            openPayload()
        } else if (textSize - addressStart > MAX_HEADER || !isHeader(byte)) {
            state = State.TEXT
        }
    }

    /** Looks for the start of an address after [byte] was added to the text. It may only be where the place [opens]. */
    private fun matchScheme(
        byte: Int,
        opens: Boolean,
    ) {
        if (lowerAscii(byte) != SCHEME[matched].code) matched = 0
        if (lowerAscii(byte) != SCHEME[matched].code || (matched == 0 && !opens)) return
        if (matched == 0) addressStart = textSize - 1
        if (++matched == SCHEME.length) {
            matched = 0
            state = State.HEADER
        }
    }

    /** Starts measuring a picture at the byte after this one. */
    private fun openPayload() {
        state = State.PAYLOAD
        payloadStart = position + 1
        payloadDigits = 0
        damaged = false
    }

    /**
     * Measures [byte] unless the address ends before it. Anything unexpected in between damages the picture, but does
     * not end it, because a browser does not go on with the page there either.
     */
    private fun takesPayload(byte: Int): Boolean {
        val escaped = escape.isNotEmpty() || byte == '&'.code || byte == '%'.code
        return when {
            scanner.ends(byte) -> false
            escaped && takesEscape(byte) -> true
            escaped && scanner.quotedByEntity -> false
            else -> {
                escape = ""
                if (isBase64(byte)) payloadDigits++
                damaged = damaged || escaped || !(isBase64(byte) || byte == '='.code || isHtmlSpace(byte))
                true
            }
        }
    }

    /** Follows an escaped character, which belongs to the payload only once it is complete. */
    private fun takesEscape(byte: Int): Boolean {
        val longer = escape + byte.toChar().lowercaseChar()
        if (base64Escapes.keys.none { it.startsWith(longer) }) return false
        val plain = base64Escapes[longer]
        if (plain != null && isBase64(plain.code)) payloadDigits++
        escape = if (plain == null) longer else ""
        return true
    }

    /** Records the measured picture and puts its delivery address into the text in its place. */
    private fun closePayload() {
        // An escape that was not completed is text after the picture.
        val name = "$origin/${pictures.size}$escape"
        val length = position - escape.length - payloadStart
        pictures += LiftedPicture(payloadStart, length, payloadDigits * BYTES_PER_GROUP / GROUP, damaged)
        escape = ""
        textSize = addressStart
        name.forEach { append(it.code) }
        state = State.TEXT
    }

    /** Adds one [byte] to the text, which keeps the limit of the text reader. */
    private fun append(byte: Int) {
        if (textSize == TEXT_ATTACHMENT_PREVIEW_MAX_BYTES) tooLarge(TEXT_ATTACHMENT_PREVIEW_MAX_BYTES)
        if (textSize == text.size) {
            text = text.copyOf(minOf(text.size * 2, TEXT_ATTACHMENT_PREVIEW_MAX_BYTES))
        }
        text[textSize++] = byte.toByte()
    }

    private companion object {
        const val SCHEME = "data:image"
        const val MAX_HEADER = 128
        const val INITIAL_TEXT = 16 * 1024
        const val BYTE = 0xff
        const val CHECK_MASK = 0xffff
        const val UTF16_BOM_LOW = 0xfe
        const val UTF16_BOM_SUM = 0xfe + 0xff
        const val GROUP = 4L
        const val BYTES_PER_GROUP = 3L
    }
}

/** Ends the reading of a file or text past its [limit]. */
private fun tooLarge(limit: Int): Nothing = throw AttachmentTooLargeToPresentException(limit.toLong(), null)

/** True for an ASCII letter or digit. */
private fun isLetterOrDigit(byte: Int) = lowerAscii(byte) in 'a'.code..'z'.code || byte in '0'.code..'9'.code

/** True for a byte that may appear between the scheme and the data of a picture address. */
private fun isHeader(byte: Int) = isLetterOrDigit(byte) || (byte > 0 && byte.toChar() in ";=.+-_/&#%")

/** True when the address header from [start] to [end] names an image type and ends by declaring base64 data. */
private fun ByteArray.declaresBase64(
    start: Int,
    end: Int,
): Boolean {
    val typed = this[start] == '/'.code.toByte() || escapeAt(start)?.value == '/'
    return typed && end - BASE64.length > start && holds(BASE64, end - BASE64.length)
}

/** True when [word], which is lower-case, stands at [index] in any case. */
private fun ByteArray.holds(
    word: String,
    index: Int,
) = index + word.length <= size && word.indices.all { lowerAscii(this[index + it].toInt()) == word[it].code }

private const val BASE64 = ";base64,"

/** How templates and URLs may write the base64 characters that are special to them, and the spaces in between. */
private val base64Escapes =
    mapOf(
        "&#43;" to '+',
        "&#47;" to '/',
        "&#61;" to '=',
        "&#x2b;" to '+',
        "&#x2f;" to '/',
        "&#x3d;" to '=',
        "%2b" to '+',
        "%2f" to '/',
        "%3d" to '=',
    ) +
        listOf(
            "&#9;",
            "&#10;",
            "&#13;",
            "&#32;",
            "&#x9;",
            "&#xa;",
            "&#xd;",
            "&#x09;",
            "&#x0a;",
            "&#x0d;",
            "&#x20;",
            "%09",
            "%0a",
            "%0d",
            "%20",
        ).associateWith { '\n' }

/** The escaped character at [index], if one stands there. */
private fun ByteArray.escapeAt(index: Int) = base64Escapes.entries.firstOrNull { (escape, _) -> holds(escape, index) }

/** Undoes every escape in [payload] in place. The room this frees becomes line breaks, which base64 ignores. */
internal fun unescapeBase64(payload: ByteArray) {
    var from = 0
    var to = 0
    while (from < payload.size) {
        val byte = payload[from]
        val escaped = if (byte == '&'.code.toByte() || byte == '%'.code.toByte()) payload.escapeAt(from) else null
        payload[to++] = escaped?.value?.code?.toByte() ?: byte
        from += escaped?.key?.length ?: 1
    }
    payload.fill('\n'.code.toByte(), to)
}

/** True for a base64 digit, padding not included. */
private fun isBase64(byte: Int) = isLetterOrDigit(byte) || byte == '+'.code || byte == '/'.code
