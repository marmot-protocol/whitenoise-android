package dev.ipf.whitenoise.android.media.pdf

private val PACKET_BEGIN = ascii("<?xpacket begin")
private val PACKET_END = ascii("<?xpacket end")
private val PROCESSING_END = ascii("?>")
private const val MAX_PACKET_BYTES = 16 * 1024 * 1024

/**
 * Replaces the content of every XMP metadata stream, document-level or attached to a page, image or font, with
 * [PdfXmpPacket] at the stream's exact length. A stream is XMP when it says so or when a `/Metadata` entry names it
 * in [named], whatever its own dictionary declares and however its packet is written. A stream this app cannot
 * decode, or re-encode at that length, refuses the plan. So does a named object stored as several streams when one
 * does not declare itself as metadata: an incremental update may have reused the number for page content, which
 * must not be overwritten. Returns the data ranges it covered.
 */
internal fun planMetadataStreams(
    bytes: PdfBytes,
    layout: PdfLayout,
    named: Set<Pair<Int, Int>>,
    plan: PdfMetadataPlan,
): List<IntRange> {
    val versions = layout.streams.filter { it.reference in named }.groupBy { it.reference }
    val ambiguous = versions.values.any { it.size > 1 && !it.all(PdfStream::declaresMetadata) }
    if (ambiguous) plan.refuse(PdfMetadataRefusal.Unsupported)
    if (plan.refusal != null) return emptyList()
    return layout.streams
        .filter { it.declaresMetadata() || it.reference in named }
        .map { stream ->
            val data = decodeStreamData(bytes, layout, stream)
            when {
                data == null -> plan.refuse(PdfMetadataRefusal.Unsupported)
                PdfXmpPacket.isReplacement(data.data) -> Unit
                else -> {
                    val packet = PdfXmpPacket.replacing(data.data)
                    val encoded =
                        if (data.compressed) data.encode(packet.head, packet.tail) else packet.fitted(data.data.size)
                    // A packet that does not fit its stream is refused rather than left as invalid XML.
                    if (encoded == null) {
                        plan.refuse(PdfMetadataRefusal.Unsupported)
                    } else {
                        plan.fields += PdfMetadataField.Xmp
                        plan.replace(stream.dataStart, encoded)
                    }
                }
            }
            stream.dataStart until stream.dataEnd
        }
}

/** Whether this stream's own dictionary says it holds XMP metadata. */
private fun PdfStream.declaresMetadata() = dict.name("Type") == "Metadata" || dict.name("Subtype") == "XML"

/**
 * Replaces any other XMP packet stored in an unfiltered stream, such as one in a stream that does not declare itself
 * as metadata, with [PdfXmpPacket] at the same length. Each packet must fill one of [plainStreams] on its own; one
 * that does not, or that has no end, refuses the plan because its extent or role cannot be trusted. [covered] ranges
 * were already handled.
 */
internal fun planLoosePackets(
    bytes: PdfBytes,
    plainStreams: List<IntRange>,
    covered: List<IntRange>,
    plan: PdfMetadataPlan,
) {
    var position = bytes.indexOf(PACKET_BEGIN, 0)
    while (position >= 0 && plan.refusal == null) {
        val begin = position
        val handled = covered.firstOrNull { begin in it }
        if (handled != null) {
            position = bytes.indexOf(PACKET_BEGIN, handled.last + 1)
            continue
        }
        val stream = plainStreams.firstOrNull { begin in it }
        val end =
            stream?.let { packetEnd(bytes, begin, it.last + 1) }?.takeIf { holdsOnly(bytes, stream, begin, it) } ?: -1
        val replacement = if (end < 0) null else replacementFor(bytes.copy(begin, end))
        when {
            end < 0 || replacement == null -> plan.refuse(PdfMetadataRefusal.Unsupported)
            replacement.isEmpty() -> Unit
            else -> {
                plan.fields += PdfMetadataField.Xmp
                plan.replace(begin, replacement)
            }
        }
        position = if (end < 0) -1 else bytes.indexOf(PACKET_BEGIN, end)
    }
}

/**
 * Whether [stream] holds nothing but the packet from [begin] until [end] and whitespace. Anything else, such as a
 * page that prints an XMP example, could be visible content.
 */
private fun holdsOnly(
    bytes: PdfBytes,
    stream: IntRange,
    begin: Int,
    end: Int,
): Boolean = end >= 0 && isBlank(bytes, stream.first, begin) && isBlank(bytes, end, stream.last + 1)

private fun isBlank(
    bytes: PdfBytes,
    from: Int,
    until: Int,
): Boolean = (from until until).all { isPdfWhitespace(bytes[it]) }

/** The same-length replacement for [packet], empty when it already is one, or null when none fits. */
private fun replacementFor(packet: ByteArray): ByteArray? =
    if (PdfXmpPacket.isReplacement(packet)) ByteArray(0) else PdfXmpPacket.replacing(packet).fitted(packet.size)

/** Where the packet opened at [begin] ends, just after its `<?xpacket end ... ?>`, before [limit], or -1. */
private fun packetEnd(
    bytes: PdfBytes,
    begin: Int,
    limit: Int,
): Int {
    val bound = minOf(limit, begin + MAX_PACKET_BYTES)
    val end = bytes.indexOf(PACKET_END, begin, bound)
    if (end < 0) return -1
    val close = bytes.indexOf(PROCESSING_END, end, minOf(bound, end + PACKET_END.size + 32))
    return if (close < 0) -1 else close + PROCESSING_END.size
}

/** Adds the object each `/Metadata` entry in this value names, at any depth, to [references]. */
internal fun PdfValue.collectMetadataReferences(references: MutableSet<Pair<Int, Int>>) {
    when (this) {
        is PdfDict ->
            entries.forEach { (key, value) ->
                if (key == "Metadata" && value is PdfRef) references += value.number to value.generation
                value.collectMetadataReferences(references)
            }
        is PdfArray -> items.forEach { it.collectMetadataReferences(references) }
        else -> Unit
    }
}
