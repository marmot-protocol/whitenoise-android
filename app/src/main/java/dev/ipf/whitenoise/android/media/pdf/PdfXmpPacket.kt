package dev.ipf.whitenoise.android.media.pdf

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.IOException
import java.io.StringReader
import javax.xml.parsers.ParserConfigurationException
import javax.xml.parsers.SAXParserFactory

private const val PDFA_NAMESPACE = "http://www.aiim.org/pdfa/ns/id/"
private const val RDF_NAMESPACE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"
private const val PACKET_TAIL = "<?xpacket end=\"w\"?>"

// The values kept for each PDF/A identification property, by local name in the PDF/A namespace.
private val PDFA_VALUES =
    mapOf(
        "part" to Regex("[1-4]"),
        "rev" to Regex("[0-9]{4}"),
        "conformance" to Regex("[ABUEFabuef]"),
    )

// Longer element text cannot hold an accepted value, so it is not collected.
private const val MAX_VALUE_CHARS = 64

// XMP nests a few levels and holds at most thousands of elements and attributes; past these the read stops.
private const val MAX_DEPTH = 64
private const val MAX_NODES = 100_000

private const val LEADING_SPACE = " \t\r\n\u000C"

// The first two bytes of a UTF-16 packet: a byte order mark, or `<` beside a NUL.
private val UTF_16_LEADS =
    mapOf(
        0xFEFF to Charsets.UTF_16BE,
        0x003C to Charsets.UTF_16BE,
        0xFFFE to Charsets.UTF_16LE,
        0x3C00 to Charsets.UTF_16LE,
    )

/** Ends the read: at the end of the first RDF graph, at a bound, or once the identification is complete. */
private class StopReading : SAXException()

/**
 * Collects the PDF/A identification of the document: properties of a top-level `rdf:Description`, as attributes or
 * as child elements, matched by namespace URI and local name, so any prefix bound to the PDF/A namespace counts and
 * a `pdfaid` prefix bound elsewhere does not. A component's profile nested deeper, such as one in an XMP pantry, is
 * ignored, and so is any RDF graph after the first. The first valid value of each property wins.
 */
private class PdfaIdentificationReader : DefaultHandler() {
    val found = mutableMapOf<String, String>()
    private var depth = 0
    private var nodes = 0
    private var rdfDepth = -1
    private var descriptionDepth = -1
    private var property: String? = null
    private val value = StringBuilder()

    override fun startElement(
        uri: String?,
        localName: String?,
        qName: String?,
        attributes: Attributes,
    ) {
        depth++
        nodes += 1 + attributes.length
        if (depth > MAX_DEPTH || nodes > MAX_NODES) throw StopReading()
        property = null
        when {
            rdfDepth < 0 && isRdf(uri, localName, "RDF") -> rdfDepth = depth
            depth == rdfDepth + 1 && isRdf(uri, localName, "Description") -> readDescription(attributes)
            depth == descriptionDepth + 1 && uri == PDFA_NAMESPACE && localName in PDFA_VALUES -> {
                property = localName
                value.clear()
            }
        }
    }

    override fun characters(
        ch: CharArray,
        start: Int,
        length: Int,
    ) {
        if (property == null) return
        if (value.length + length > MAX_VALUE_CHARS) property = null else value.append(ch, start, length)
    }

    override fun endElement(
        uri: String?,
        localName: String?,
        qName: String?,
    ) {
        property?.let { keep(PDFA_NAMESPACE, it, value.toString()) }
        property = null
        if (depth == rdfDepth) throw StopReading()
        if (depth == descriptionDepth) descriptionDepth = -1
        depth--
    }

    // Packets with a DTD are refused before parsing; this keeps any other external reference unread.
    override fun resolveEntity(
        publicId: String?,
        systemId: String?,
    ): InputSource = throw StopReading()

    private fun readDescription(attributes: Attributes) {
        descriptionDepth = depth
        for (index in 0 until attributes.length) {
            keep(attributes.getURI(index), attributes.getLocalName(index), attributes.getValue(index))
        }
    }

    private fun keep(
        uri: String?,
        localName: String?,
        raw: String,
    ) {
        if (uri != PDFA_NAMESPACE || localName == null || localName in found) return
        val candidate = raw.trim()
        if (PDFA_VALUES[localName]?.matches(candidate) == true) found[localName] = candidate
        // Part and conformance complete the identification, with the revision too for part 4.
        val needed = if (found["part"] == "4") PDFA_VALUES.size else PDFA_VALUES.size - 1
        if ("part" in found && "conformance" in found && found.size >= needed) throw StopReading()
    }
}

private fun isRdf(
    uri: String?,
    localName: String?,
    name: String,
) = uri == RDF_NAMESPACE && localName == name

/**
 * The packet as text: UTF-16 when a byte order mark or a NUL beside the first `<` says so, otherwise UTF-8, without
 * the byte order mark and leading white space. The parser reads this same text, so the prolog check below and the
 * parse cannot disagree about the encoding.
 */
private fun packetText(packet: ByteArray): String {
    val first = packet.getOrElse(0) { 0 }.toInt() and BYTE_MASK
    val second = packet.getOrElse(1) { 0 }.toInt() and BYTE_MASK
    val charset = UTF_16_LEADS[(first shl Byte.SIZE_BITS) or second] ?: Charsets.UTF_8
    return String(packet, charset).removePrefix("\uFEFF").trimStart { it in LEADING_SPACE }
}

/**
 * Whether [text] reaches its root element past only white space, comments and processing instructions. A document
 * type declaration, which could declare entities or name an external subset, or anything else there, fails.
 */
private fun prologEndsAtElement(text: String): Boolean {
    var index = 0
    while (index >= 0) {
        while (index < text.length && text[index] in LEADING_SPACE) index++
        index =
            when {
                text.startsWith("<?", index) -> pastEnd(text, index, "<?", "?>")
                text.startsWith("<!--", index) -> pastEnd(text, index, "<!--", "-->")
                else -> break
            }
    }
    return index >= 0 && text.startsWith("<", index) && text.getOrNull(index + 1)?.let { it !in "!?/" } == true
}

/** The index just past the [close] that ends the construct [open] starts at [from], or -1 when it never closes. */
private fun pastEnd(
    text: String,
    from: Int,
    open: String,
    close: String,
): Int = text.indexOf(close, from + open.length).let { if (it < 0) it else it + close.length }

/**
 * The PDF/A identification in [packet], read in one namespace-aware pass. A packet with a DTD is refused before any
 * parser sees it, so no entity is declared, expanded or fetched. The read is bounded by the packet size its callers
 * allow, nesting depth and node count, and stops early once complete. Malformed XML keeps what was read before the
 * error.
 */
private fun pdfaIdentification(packet: ByteArray): Map<String, String> {
    val reader = PdfaIdentificationReader()
    val text = packetText(packet)
    if (!prologEndsAtElement(text)) return reader.found
    try {
        SAXParserFactory
            .newInstance()
            .apply { isNamespaceAware = true }
            .newSAXParser()
            .parse(InputSource(StringReader(text)), reader)
    } catch (_: SAXException) {
        // A stop or malformed XML: keep what was read.
    } catch (_: IOException) {
        // Not expected from in-memory text: keep what was read.
    } catch (_: ParserConfigurationException) {
        // No namespace-aware parser: nothing is read.
    }
    return reader.found
}

/**
 * The XMP packet that replaces a document's metadata. Carries the original PDF/A identification.
 * PDF/UA identification is dropped because its required document title is also removed.
 */
internal class PdfXmpPacket private constructor(
    val head: ByteArray,
    val tail: ByteArray,
) {
    /** The packet padded with spaces to exactly [length] bytes, or null when it does not fit. */
    fun fitted(length: Int): ByteArray? {
        if (length < head.size + tail.size) return null
        return head + ByteArray(length - head.size - tail.size) { ' '.code.toByte() } + tail
    }

    companion object {
        /** The replacement for [original], keeping only its PDF/A identification. */
        fun replacing(original: ByteArray): PdfXmpPacket {
            val found = pdfaIdentification(original)
            val identification =
                buildString {
                    found["part"]?.let { part ->
                        append(attribute("xmlns:pdfaid", PDFA_NAMESPACE))
                        append(attribute("pdfaid:part", part))
                        if (part == "4") found["rev"]?.let { append(attribute("pdfaid:rev", it)) }
                        found["conformance"]?.let { append(attribute("pdfaid:conformance", it.uppercase())) }
                    }
                }
            val description =
                if (identification.isEmpty()) "" else "<rdf:Description${attribute("rdf:about", "")}$identification/>"
            val head =
                "<?xpacket begin=\"\uFEFF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n" +
                    "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">" +
                    "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
                    description +
                    "</rdf:RDF></x:xmpmeta>\n"
            return PdfXmpPacket(head.toByteArray(Charsets.UTF_8), ascii(PACKET_TAIL))
        }

        /** Whether [content] already is a replacement packet, padded or not, or holds only white space. */
        fun isReplacement(content: ByteArray): Boolean {
            if (content.all { isPdfWhitespace(it.toInt() and BYTE_MASK) }) return true
            val packet = replacing(content)
            return content.withoutWhitespace().contentEquals((packet.head + packet.tail).withoutWhitespace())
        }

        private fun attribute(
            name: String,
            value: String,
        ): String = " $name=\"$value\""

        private fun ByteArray.withoutWhitespace(): ByteArray {
            val kept = filterNot { isPdfWhitespace(it.toInt() and BYTE_MASK) }
            return kept.toByteArray()
        }
    }
}
