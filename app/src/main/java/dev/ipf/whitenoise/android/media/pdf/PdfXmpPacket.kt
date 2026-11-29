package dev.ipf.whitenoise.android.media.pdf

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.ext.DefaultHandler2
import java.io.ByteArrayInputStream
import java.io.IOException
import javax.xml.parsers.ParserConfigurationException
import javax.xml.parsers.SAXParserFactory

private const val PDFA_NAMESPACE = "http://www.aiim.org/pdfa/ns/id/"
private const val RDF_NAMESPACE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"
private const val LEXICAL_HANDLER = "http://xml.org/sax/properties/lexical-handler"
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

/** Ends the read: at a DTD, at a bound, or once the identification is complete. */
private class StopReading : SAXException()

/**
 * Collects the PDF/A identification of the document: properties of a top-level `rdf:Description`, as attributes or
 * as child elements, matched by namespace URI and local name, so any prefix bound to the PDF/A namespace counts and
 * a `pdfaid` prefix bound elsewhere does not. A component's profile nested deeper, such as one in an XMP pantry, is
 * ignored. The first valid value of each property wins.
 */
private class PdfaIdentificationReader : DefaultHandler2() {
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
        if (depth == descriptionDepth) descriptionDepth = -1
        if (depth == rdfDepth) rdfDepth = -1
        depth--
    }

    // A DTD could declare entities or name an external subset; the read stops before either is processed.
    override fun startDTD(
        name: String?,
        publicId: String?,
        systemId: String?,
    ): Unit = throw StopReading()

    // The two-argument form delegates here.
    override fun resolveEntity(
        name: String?,
        publicId: String?,
        baseURI: String?,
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
 * The PDF/A identification in [packet], read in one namespace-aware pass that honors the packet's own encoding.
 * The read is bounded by the packet size its callers allow, nesting depth and node count, and stops early once
 * complete. A packet with a DTD yields nothing, so no entity is expanded or fetched; malformed XML keeps what was
 * read before the error.
 */
private fun pdfaIdentification(packet: ByteArray): Map<String, String> {
    val reader = PdfaIdentificationReader()
    // Leading ASCII white space is ignored, as before; an XML declaration is only valid as the very first
    // characters. NUL is not skipped, so a UTF-16 packet without a byte order mark keeps its first byte.
    val start = packet.indexOfFirst { it.toInt().toChar() !in LEADING_SPACE }
    val body = if (start > 0 && packet[start] == '<'.code.toByte()) packet.copyOfRange(start, packet.size) else packet
    try {
        val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()
        // Reports a DTD to startDTD; a parser without this property throws and nothing is read.
        parser.setProperty(LEXICAL_HANDLER, reader)
        parser.parse(InputSource(ByteArrayInputStream(body)), reader)
    } catch (_: SAXException) {
        // A stop, a parser without DTD reporting, or malformed XML: keep what was read.
    } catch (_: IOException) {
        // Unreadable encoding: keep what was read.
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
