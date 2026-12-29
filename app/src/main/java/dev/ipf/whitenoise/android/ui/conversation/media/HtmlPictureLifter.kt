package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import dev.ipf.whitenoise.android.media.toByteArrayWithin
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.UUID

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

/** Where one embedded picture's base64 text sits in the file. [size] is its length once decoded. */
internal class LiftedPicture(
    val start: Int,
    val length: Int,
    val size: Long,
)

/** The file's text with every embedded picture replaced by the address `[origin]/<index in pictures>`. */
internal class LiftedHtml(
    val text: ByteArray,
    val origin: String,
    val pictures: List<LiftedPicture>,
)

/** A web origin that cannot exist and that the sender cannot guess, made anew for each opening. */
internal fun newHtmlPictureOrigin(): String = "https://${UUID.randomUUID().toString().replace("-", "")}.invalid"

/** Streams this file once, keeping only its text in memory. [cancellationCheck] runs before every chunk. */
internal fun HtmlReaderBytes.liftPictures(
    origin: String = newHtmlPictureOrigin(),
    cancellationCheck: () -> Unit = {},
): LiftedHtml = HtmlPictureLifter(origin, cancellationCheck).also(::copyTo).finish()

/**
 * Moves the payload of each `data:image/...;base64,` address out of the text while the file streams past. Only the
 * payload's place in the file is kept. UTF-16 text is never searched, so such a file keeps the text limit in total.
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

    // The address being matched: how much of the scheme, where it began in the text, and the quote before it.
    private var matched = 0
    private var addressStart = 0
    private var quote = 0

    private var payloadStart = 0
    private var payloadDigits = 0L
    private var afterLineBreak = false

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
            append(byte)
            if (state == State.HEADER) readHeader(byte)
            if (state == State.TEXT && !utf16) matchScheme(byte)
        }
        position++
    }

    /** Follows an address header after [byte] was added to the text, up to its data or to where it stops being one. */
    private fun readHeader(byte: Int) {
        if (byte == ','.code && endsWithBase64()) {
            openPayload()
        } else if (textSize - addressStart > MAX_HEADER || !isHeader(byte)) {
            state = State.TEXT
        }
    }

    /** Looks for the start of an address after [byte] was added to the text. */
    private fun matchScheme(byte: Int) {
        if (lower(byte) != SCHEME[matched].code) matched = 0
        if (lower(byte) != SCHEME[matched].code) return
        if (matched == 0) {
            addressStart = textSize - 1
            quote = if (addressStart == 0) 0 else text[addressStart - 1].toInt()
        }
        if (++matched == SCHEME.length) {
            matched = 0
            state = State.HEADER
        }
    }

    /** True when the collected address header ends by declaring base64 data. */
    private fun endsWithBase64(): Boolean {
        val start = textSize - BASE64.length
        return start > addressStart && BASE64.indices.all { lower(text[start + it].toInt()) == BASE64[it].code }
    }

    /** Starts measuring a picture at the byte after this one. */
    private fun openPayload() {
        state = State.PAYLOAD
        payloadStart = position + 1
        payloadDigits = 0
        afterLineBreak = false
    }

    /** Only a quoted address may be wrapped over lines, which a browser removes again. */
    private fun takesPayload(byte: Int): Boolean {
        val digit = isBase64(byte)
        val lineBreak = byte == '\n'.code || byte == '\r'.code
        val indent = afterLineBreak && (byte == ' '.code || byte == '\t'.code)
        val wrapped = (lineBreak || indent) && (quote == '"'.code || quote == '\''.code)
        if (digit) payloadDigits++
        afterLineBreak = wrapped
        return digit || wrapped || byte == '='.code
    }

    /** Records the measured picture and puts its delivery address into the text in its place. */
    private fun closePayload() {
        val name = "$origin/${pictures.size}"
        pictures += LiftedPicture(payloadStart, position - payloadStart, payloadDigits * BYTES_PER_GROUP / GROUP)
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
        const val SCHEME = "data:image/"
        const val BASE64 = ";base64,"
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

/** The lower-case form of an ASCII letter, or [byte] itself. */
private fun lower(byte: Int) = if (byte in 'A'.code..'Z'.code) byte + ('a' - 'A') else byte

/** True for an ASCII letter or digit. */
private fun isLetterOrDigit(byte: Int) = lower(byte) in 'a'.code..'z'.code || byte in '0'.code..'9'.code

/** True for a byte that may appear between the scheme and the data of a picture address. */
private fun isHeader(byte: Int) = isLetterOrDigit(byte) || (byte > 0 && byte.toChar() in ";=.+-_")

/** True for a base64 digit, padding not included. */
private fun isBase64(byte: Int) = isLetterOrDigit(byte) || byte == '+'.code || byte == '/'.code
