package dev.ipf.whitenoise.android.media.pdf

private const val PERCENT = '%'.code
private const val LF = 10
private const val CR = 13
private val ENDOBJ = ascii("endobj")

/**
 * Walks every `N G obj` and `trailer` in [bytes] in file order, which covers every revision an incremental update
 * left behind. Comments between objects are skipped. Stream data is skipped by its direct `/Length` when that is
 * exact, and by its `endstream` otherwise, so binary data is not read as syntax. An object that does not parse is
 * passed over but remembered, so the plan can refuse when it needed that object. A trailer, an object header, a
 * stream's dictionary or an object that names a `/Metadata` stream that does not read marks the structure
 * unreadable, because whatever it holds or names would go unseen. All reads share one work budget.
 */
internal class PdfObjectWalk(
    private val bytes: PdfBytes,
) {
    private val parser = PdfValueParser(bytes)
    private val index = PdfObjectIndex()
    private val trailers = mutableListOf<PdfDict>()
    private val streams = mutableListOf<PdfStream>()
    private val plainStreams = mutableListOf<IntRange>()
    private val unreadable = mutableSetOf<Int>()
    private val infoLike = mutableListOf<Pair<Int, Int>>()
    private val embeddedInfo = mutableListOf<PdfValue>()
    private val strings = mutableListOf<IntRange>()
    private val guessed = mutableListOf<PdfGuessedStream>()
    private val metadataReferences = mutableSetOf<Pair<Int, Int>>()
    private var unreadableStructure = false

    // Once one stream has no `endstream` after it, no later stream can have one, so later searches stop at once.
    private var endstreamMissingFrom = Int.MAX_VALUE

    fun walk(): PdfLayout {
        var position = 0
        while (position < bytes.size - OBJ.size) {
            val byte = bytes[position]
            position =
                when {
                    byte == PERCENT -> endOfLine(position)
                    isPdfDigit(byte) && (position == 0 || !isPdfRegular(bytes[position - 1])) -> visitObject(position)
                    byte == 't'.code && bytes.isKeywordAt(position, TRAILER) -> visitTrailer(position)
                    else -> position + 1
                }
        }
        return PdfLayout(
            index,
            trailers,
            streams,
            plainStreams,
            unreadable,
            infoLike,
            embeddedInfo,
            guessed,
            strings,
            metadataReferences,
            unreadableStructure,
        )
    }

    private fun endOfLine(from: Int): Int {
        var position = from
        while (position < bytes.size && bytes[position] != LF && bytes[position] != CR) position++
        return position
    }

    private fun visitTrailer(keyword: Int): Int =
        try {
            val dict = parser.parse(keyword + TRAILER.size) as? PdfDict ?: pdfSyntaxError()
            dict.collectStringRanges(strings)
            trailers += dict
            dict.end
        } catch (_: PdfSyntaxException) {
            unreadableStructure = true
            keyword + TRAILER.size
        }

    @Suppress("ReturnCount") // A number outside an object header is skipped without parsing a value.
    private fun visitObject(start: Int): Int {
        val numberEnd = digitEnd(start)
        val generationStart = bytes.skipSpace(numberEnd)
        if (generationStart == numberEnd) return numberEnd
        val generationEnd = digitEnd(generationStart)
        if (generationEnd == generationStart) return numberEnd
        val keyword = bytes.skipSpace(generationEnd)
        if (keyword == generationEnd || !bytes.isKeywordAt(keyword, OBJ)) return numberEnd
        val number = headerInt(start, numberEnd)
        val generation = headerInt(generationStart, generationEnd)
        if (number == null || generation == null) {
            unreadableStructure = true
            return numberEnd
        }
        return visitValue(number, generation, keyword + OBJ.size)
    }

    /** Reads the value of object [number] [generation] that starts at [next], and its stream if one follows. */
    private fun visitValue(
        number: Int,
        generation: Int,
        next: Int,
    ): Int {
        val value =
            try {
                parser.parse(next)
            } catch (_: PdfSyntaxException) {
                unreadable += number
                if (!unreadableStructure && (holdsStream(next) || namesMetadata(next))) unreadableStructure = true
                null
            } ?: return next
        value.collectStringRanges(strings)
        value.collectMetadataReferences(metadataReferences)
        index.add(number, generation, value.start)
        return if (value is PdfDict) visitDict(number to generation, value) else value.end
    }

    private fun visitDict(
        reference: Pair<Int, Int>,
        value: PdfDict,
    ): Int {
        value.entries.forEach { (key, entry) -> if (key.startsWith("PTEX.")) embeddedInfo += entry }
        val streamKeyword = bytes.skipSpace(value.end)
        if (bytes.isKeywordAt(streamKeyword, STREAM)) return visitStream(reference, value, streamKeyword)
        if (isInfoLike(value)) infoLike += reference
        return value.end
    }

    /** Whether the object whose value starts at [from] has a `stream` keyword before its `endobj`. */
    private fun holdsStream(from: Int): Boolean = bytes.indexOf(STREAM, from, objectEnd(from)) >= 0

    /**
     * Whether the object whose value starts at [from] has a `/Metadata` name before its `endobj`. The stream it names
     * may declare no type, so losing the reference would leave its packet unseen.
     */
    private fun namesMetadata(from: Int): Boolean = containsName(bytes, "Metadata", from, objectEnd(from))

    private fun objectEnd(from: Int): Int = bytes.indexOf(ENDOBJ, from).takeIf { it >= 0 } ?: bytes.size

    private fun visitStream(
        reference: Pair<Int, Int>,
        dict: PdfDict,
        keyword: Int,
    ): Int {
        val dataStart = bytes.streamDataStart(keyword)
        val declared = (dict["Length"] as? PdfNumber)?.intOrNull()
        val verifiedEnd =
            declared
                ?.takeIf { it >= 0 && dataStart.toLong() + it <= bytes.size }
                ?.let { dataStart + it }
                ?.takeIf { bytes.matches(bytes.skipSpace(it), ENDSTREAM) }
        val endKeyword =
            when {
                verifiedEnd != null -> bytes.skipSpace(verifiedEnd)
                dataStart >= endstreamMissingFrom -> -1
                else -> bytes.indexOf(ENDSTREAM, dataStart).also { if (it < 0) endstreamMissingFrom = dataStart }
            }
        if (verifiedEnd == null) guessed += PdfGuessedStream(dict["Length"], dataStart, endKeyword)
        if (endKeyword < 0) {
            unreadable += reference.first
            return dataStart
        }
        val dataEnd = verifiedEnd ?: bytes.streamDataEnd(dataStart, endKeyword)
        if (dict.name("Type") == "XRef") trailers += dict
        if (dict.filters()?.isEmpty() == true) plainStreams += dataStart until dataEnd
        // Every stream is kept: a `/Metadata` entry that names one may come later in the file.
        streams += PdfStream(reference, dict, dataStart, dataEnd, exact = verifiedEnd != null)
        return endKeyword + ENDSTREAM.size
    }

    private fun digitEnd(start: Int): Int {
        var end = start
        while (end < bytes.size && isPdfDigit(bytes[end])) end++
        return end
    }

    private fun headerInt(
        start: Int,
        end: Int,
    ): Int? =
        if (end - start > Int.MAX_VALUE.toString().length) {
            null
        } else {
            String(bytes.copy(start, end), Charsets.ISO_8859_1).toIntOrNull()
        }
}
