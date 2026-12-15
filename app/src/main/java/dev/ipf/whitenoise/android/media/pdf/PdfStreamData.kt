package dev.ipf.whitenoise.android.media.pdf

import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.zip.Adler32
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater

private const val MAX_DECODED_STREAM = 32 * 1024 * 1024
private const val EOL_SLACK = 2

/** Decoded data of one stream and how to write it back at exactly its original length. */
internal class PdfStreamData(
    val stream: PdfStream,
    val end: Int,
    val compressed: Boolean,
    val data: ByteArray,
) {
    /** The bytes that replace the stream's data so it decodes to [prefix], padding spaces, then [suffix]. */
    @Suppress("ReturnCount") // A plain stream that does not fit, a plain one that does, and a compressed one.)
    fun encode(
        prefix: ByteArray,
        suffix: ByteArray,
    ): ByteArray? {
        val length = end - stream.dataStart
        if (!compressed) {
            if (prefix.size + suffix.size > length) return null
            return prefix + ByteArray(length - prefix.size - suffix.size) { ' '.code.toByte() } + suffix
        }
        return PdfFlate.encodeExactly(prefix, suffix, length)
    }
}

/**
 * Reads [stream]'s data when it is stored plainly or with `/FlateDecode` alone and no predictor, returning null
 * for any other encoding, data that does not inflate within bounds, or a length that cannot be confirmed. An
 * indirect `/Length` is resolved through [layout].
 */
@Suppress("ReturnCount") // Each malformed-input check exits at once, so later reads never see unchecked data.)
internal fun decodeStreamData(
    bytes: PdfBytes,
    layout: PdfLayout,
    stream: PdfStream,
    maximumDecodedBytes: Int = MAX_DECODED_STREAM,
): PdfStreamData? {
    val filters = stream.dict.filters() ?: return null
    val compressed =
        when {
            filters.isEmpty() -> false
            filters == listOf("FlateDecode") || filters == listOf("Fl") -> true
            else -> return null
        }
    if (!hasNoPrediction(stream.dict["DecodeParms"])) return null
    val end = exactStreamEnd(bytes, layout, stream) ?: return null
    if (end - stream.dataStart > MAX_DECODED_STREAM) return null
    val limit = minOf(maximumDecodedBytes, MAX_DECODED_STREAM)
    if (!compressed && end - stream.dataStart > limit) return null
    val raw = bytes.copy(stream.dataStart, end)
    val data = if (compressed) PdfFlate.inflate(raw, limit) ?: return null else raw
    return PdfStreamData(stream, end, compressed, data)
}

/** Whether `/DecodeParms` [parameters] leave zlib data as it is: absent, null, or no predictor (`/Predictor 1`). */
private fun hasNoPrediction(parameters: PdfValue?): Boolean =
    when (parameters) {
        null -> true
        is PdfKeyword -> parameters.word == "null"
        is PdfDict ->
            parameters.entries.all { (key, value) -> key == "Predictor" && (value as? PdfNumber)?.text == "1" }
        is PdfArray -> parameters.items.size == 1 && hasNoPrediction(parameters.items[0])
        else -> false
    }

/** Where [stream]'s data ends by its `/Length`, resolving an indirect length, or null when it cannot be known. */
@Suppress("ReturnCount") // Each malformed-input check exits at once, so later reads never see unchecked data.)
private fun exactStreamEnd(
    bytes: PdfBytes,
    layout: PdfLayout,
    stream: PdfStream,
): Int? {
    if (stream.exact) return stream.dataEnd
    val reference = stream.dict["Length"] as? PdfRef ?: return null
    val position = layout.positions(reference.number, reference.generation).singleOrNull() ?: return null
    val length = (PdfValueParser(bytes).parse(position) as? PdfNumber)?.intOrNull() ?: return null
    val end = stream.dataStart.toLong() + length
    return end.toInt().takeIf { length >= 0 && end in stream.dataEnd.toLong()..stream.dataEnd.toLong() + EOL_SLACK }
}

private const val CHUNK = 16 * 1024
private const val ZLIB_HEADER_SIZE = 2
private const val ADLER_SIZE = 4
private const val STORED_HEADER_SIZE = 5
private const val STORED_MAX = 0xFFFF
private const val ZLIB_CMF = 0x78
private const val ZLIB_FLG_BEST = 0xDA
private const val SPACE = ' '.code.toByte()
private const val SHIFT_BYTE = 8
private const val SHIFT_2 = 16
private const val SHIFT_3 = 24

/** Bounded zlib (`/FlateDecode`) reading and same-length rewriting for metadata streams. */
internal object PdfFlate {
    /** Inflates [compressed], or returns null when it is not zlib data or inflates past [limit] bytes. */
    @Suppress("ReturnCount") // Not zlib, too large and finished are separate exits.)
    fun inflate(
        compressed: ByteArray,
        limit: Int,
    ): ByteArray? {
        val inflater = Inflater()
        return try {
            inflater.setInput(compressed)
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(CHUNK)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count == 0 && !inflater.finished()) return null
                if (output.size() + count > limit) return null
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        } catch (_: DataFormatException) {
            null
        } finally {
            inflater.end()
        }
    }

    /**
     * Encodes [prefix] then [suffix] as one zlib stream of exactly [length] bytes, or returns null when it cannot
     * fit. [prefix] is compressed; [suffix] follows in stored blocks after enough spaces to fill [length], so the
     * stream decodes to [prefix], those spaces, then [suffix], and ends exactly where the original data ended.
     */
    fun encodeExactly(
        prefix: ByteArray,
        suffix: ByteArray,
        length: Int,
    ): ByteArray? {
        val compressed = deflateFlushed(prefix)
        val room = length - ZLIB_HEADER_SIZE - compressed.size - ADLER_SIZE
        var blocks = 1
        while (room - STORED_HEADER_SIZE * blocks > STORED_MAX * blocks) blocks++
        val stored = room - STORED_HEADER_SIZE * blocks
        if (stored < suffix.size) return null
        val tail = ByteArray(stored - suffix.size) { SPACE } + suffix
        val output = ByteArrayOutputStream(length)
        output.write(ZLIB_CMF)
        output.write(ZLIB_FLG_BEST)
        output.write(compressed)
        writeStoredBlocks(output, tail, blocks)
        val adler = Adler32().apply { update(prefix) }.apply { update(tail) }.value
        output.write((adler ushr SHIFT_3).toInt())
        output.write((adler ushr SHIFT_2).toInt())
        output.write((adler ushr SHIFT_BYTE).toInt())
        output.write(adler.toInt())
        return output.toByteArray().takeIf { it.size == length }
    }

    /** Raw deflate of [input] ending on a byte boundary with no final block, so stored blocks can follow. */
    private fun deflateFlushed(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        return try {
            deflater.setInput(input)
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(CHUNK)
            do {
                val count = deflater.deflate(buffer, 0, buffer.size, Deflater.SYNC_FLUSH)
                output.write(buffer, 0, count)
            } while (count == buffer.size)
            output.toByteArray()
        } finally {
            deflater.end()
        }
    }

    /** Writes [data] as [blocks] stored deflate blocks of near-equal size, the last one final. */
    private fun writeStoredBlocks(
        output: ByteArrayOutputStream,
        data: ByteArray,
        blocks: Int,
    ) {
        var offset = 0
        for (block in 0 until blocks) {
            val size = (data.size - offset) / (blocks - block)
            output.write(if (block == blocks - 1) 1 else 0)
            output.write(size and BYTE_MASK)
            output.write(size ushr SHIFT_BYTE)
            output.write(size.inv() and BYTE_MASK)
            output.write((size.inv() ushr SHIFT_BYTE) and BYTE_MASK)
            output.write(data, offset, size)
            offset += size
        }
    }
}

private const val INDEX_SHIFT = 32
private const val LOW_BITS = 0xFFFFFFFFL
private const val MAX_OBJECTS = 250_000
private const val INITIAL_OBJECTS = 256

/** A stream the metadata plan reads: its object number and generation, its dictionary and its data range. */
internal class PdfStream(
    val reference: Pair<Int, Int>,
    val dict: PdfDict,
    val dataStart: Int,
    val dataEnd: Int,
    /** Whether a direct `/Length` confirmed [dataEnd]; otherwise it was found from `endstream`. */
    val exact: Boolean,
)

/**
 * A stream whose end was found by searching for `endstream`, because its `/Length` was indirect or wrong: [length]
 * is its declared `/Length` and [endKeyword] where the search stopped, or -1 when no `endstream` followed.
 */
internal class PdfGuessedStream(
    val length: PdfValue?,
    val dataStart: Int,
    val endKeyword: Int,
)

/** What one walk over an uncompressed PDF file found. [streams] holds every stream it could delimit. */
internal class PdfLayout(
    private val objects: PdfObjectIndex,
    val trailers: List<PdfDict>,
    val streams: List<PdfStream>,
    /** Data ranges of streams stored without a filter. */
    val plainStreams: List<IntRange>,
    /** Numbers of objects whose header was found but whose value could not be read. */
    val unreadable: Set<Int>,
    /** Plain dictionary objects shaped like document information, which a trailer may no longer name. */
    val infoLike: List<Pair<Int, Int>>,
    /** Values of pdfTeX's private `/PTEX.*` entries: an embedded figure's file name and document information. */
    val embeddedInfo: List<PdfValue>,
    /** Streams whose end the walk had to guess; the plan confirms each before trusting what followed it. */
    val guessed: List<PdfGuessedStream>,
    val strings: List<IntRange>,
    /** Objects a `/Metadata` entry names in an uncompressed object. */
    val metadataReferences: Set<Pair<Int, Int>>,
    /** Whether a trailer, an object header or a stream's dictionary could not be read, so it may hide metadata. */
    val unreadableStructure: Boolean,
) {
    /** Every uncompressed object numbered [number] with [generation], oldest revision first. */
    fun positions(
        number: Int,
        generation: Int,
    ): List<Int> = objects.find(number, generation)
}

/** Uncompressed objects by number, built during the walk and sorted once. */
internal class PdfObjectIndex {
    private var keys = LongArray(INITIAL_OBJECTS)
    private var positions = IntArray(INITIAL_OBJECTS)
    private var generations = IntArray(INITIAL_OBJECTS)
    private var count = 0
    private var sorted: LongArray? = null
    private val positionsByNumber = mutableMapOf<Int, Map<Int, List<Int>>>()

    fun add(
        number: Int,
        generation: Int,
        position: Int,
    ) {
        if (count == MAX_OBJECTS) pdfSyntaxError()
        if (count == keys.size) {
            keys = keys.copyOf(count * 2)
            positions = positions.copyOf(count * 2)
            generations = generations.copyOf(count * 2)
        }
        keys[count] = (number.toLong() shl INDEX_SHIFT) or count.toLong()
        positions[count] = position
        generations[count] = generation
        count++
    }

    /** Resolves a number's generations once, preserving file order within each generation. */
    fun find(
        number: Int,
        generation: Int,
    ): List<Int> = positionsByNumber.getOrPut(number) { positionsFor(number) }[generation].orEmpty()

    private fun positionsFor(number: Int): Map<Int, List<Int>> {
        val index = sorted ?: keys.copyOf(count).also { it.sort() }.also { sorted = it }
        var low = 0
        var high = index.size
        val key = number.toLong() shl INDEX_SHIFT
        while (low < high) {
            val middle = (low + high) ushr 1
            if (index[middle] < key) low = middle + 1 else high = middle
        }
        val found = mutableMapOf<Int, MutableList<Int>>()
        while (low < index.size && (index[low] ushr INDEX_SHIFT) == number.toLong()) {
            val record = (index[low] and LOW_BITS).toInt()
            found.getOrPut(generations[record]) { mutableListOf() } += positions[record]
            low++
        }
        return found
    }
}

private val INFO_KEYS = setOf("Author", "Creator", "Producer", "CreationDate", "ModDate")
private val CONTENT_KEYS = setOf("Type", "Subtype", "Parent", "Rect", "P", "FT", "Kids", "Contents")

/**
 * Whether [dict] looks like a document-information dictionary: it has an author, app or date entry and none of the
 * keys that mark page content, annotations, form fields or other typed objects.
 */
internal fun isInfoLike(dict: PdfDict): Boolean = dict.entries.any { it.first in INFO_KEYS } && !hasContentKeys(dict)

/** Whether [dict] has a key that marks page content, an annotation, a form field or another typed object. */
internal fun hasContentKeys(dict: PdfDict): Boolean = dict.entries.any { it.first in CONTENT_KEYS }

private val EMPTY_LITERAL = ascii("()")
private val EMPTY_HEX = ascii("<>")

/** The metadata kind of one document-information dictionary [key]. */
internal fun infoField(key: String): PdfMetadataField =
    when (key) {
        "Author" -> PdfMetadataField.Author
        "Title", "Subject", "Keywords" -> PdfMetadataField.Description
        "Creator", "Producer" -> PdfMetadataField.Software
        "CreationDate", "ModDate" -> PdfMetadataField.Dates
        else -> PdfMetadataField.Other
    }

private val TRAPPED_STATES = setOf("true", "false", "unknown")

/**
 * Empties every string in a document-information dictionary [dict], however deeply nested, by overwriting it with
 * `()` or `<>` and spaces. A value written as a name, which could carry an author or app, becomes `()` and spaces
 * too. Keys, `/Trapped`'s state in any letter case and the dictionary's length stay. [edit] receives each overwrite;
 * each indirect reference is added to [references], once per use, for the caller to empty.
 */
internal fun blankInfoStrings(
    dict: PdfDict,
    fields: MutableSet<PdfMetadataField>,
    references: MutableList<PdfRef>,
    edit: (Int, ByteArray) -> Unit,
): Boolean =
    dict.entries.all { (key, value) ->
        (key == "Trapped" && (value as? PdfName)?.name?.lowercase(Locale.ROOT) in TRAPPED_STATES) ||
            blankValue(value, infoField(key), fields, references, edit)
    }

private fun blankValue(
    value: PdfValue,
    field: PdfMetadataField,
    fields: MutableSet<PdfMetadataField>,
    references: MutableList<PdfRef>,
    edit: (Int, ByteArray) -> Unit,
): Boolean =
    when (value) {
        is PdfString -> {
            if (!value.isEmpty) {
                fields += field
                edit(value.start, blankString(value))
            }
            true
        }
        is PdfRef -> references.add(value)
        is PdfArray -> value.items.all { blankValue(it, field, fields, references, edit) }
        is PdfDict -> value.entries.all { (_, nested) -> blankValue(nested, field, fields, references, edit) }
        is PdfName -> {
            if (value.name.isNotEmpty()) {
                fields += field
                edit(value.start, blankName(value))
            }
            true
        }
        else -> true
    }

/** An empty literal string padded with spaces to the length of a non-empty name, which is at least two bytes. */
private fun blankName(value: PdfName): ByteArray {
    val padding = value.end - value.start - EMPTY_LITERAL.size
    return EMPTY_LITERAL + ByteArray(padding) { ' '.code.toByte() }
}

/** An empty string of the same kind as [value], padded with spaces to its length. */
internal fun blankString(value: PdfString): ByteArray {
    val empty = if (value.hex) EMPTY_HEX else EMPTY_LITERAL
    return empty + ByteArray(value.end - value.start - empty.size) { ' '.code.toByte() }
}
