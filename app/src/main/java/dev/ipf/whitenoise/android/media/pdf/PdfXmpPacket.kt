package dev.ipf.whitenoise.android.media.pdf

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.IOException
import java.io.Reader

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

// Bound the depth and work across XML tokens, including ignored text and attributes.
private const val MAX_DEPTH = 64
private const val MAX_XML_ITEMS = 100_000
private const val MAX_TAG_ATTRIBUTES = 128

private const val LEADING_SPACE = " \t\r\n\u000C"

// The first two bytes of a UTF-16 packet: a byte order mark, or `<` beside a NUL.
private val UTF_16_LEADS =
    mapOf(
        0xFEFF to Charsets.UTF_16BE,
        0x003C to Charsets.UTF_16BE,
        0xFFFE to Charsets.UTF_16LE,
        0x3C00 to Charsets.UTF_16LE,
    )

/**
 * Collects PDF/A identification from the first RDF graph using the namespace URI and local name. Only attributes
 * and direct child elements of its top-level descriptions count. The first valid value of each property wins.
 */
private class PdfaIdentificationReader {
    val found = mutableMapOf<String, String>()
    private val parser = Xml.newPullParser()
    private var rdfDepth = -1
    private var descriptionDepth = -1
    private var property: String? = null
    private var complete = false
    private val value = StringBuilder()

    /** Reads the bounded packet prefix, keeping any identification found before a read error. */
    fun read(input: Reader) {
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(input)
        var items = 0
        while (!complete) {
            val event = nextToken()
            items += if (event == XmlPullParser.START_TAG) startTagItems() else 1
            if (items > MAX_XML_ITEMS || parser.depth > MAX_DEPTH || reachedEnd(event)) break
            when (event) {
                XmlPullParser.START_TAG -> startElement()
                XmlPullParser.END_TAG -> endElement()
                XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF -> appendText()
            }
        }
    }

    /** Android reports some malformed attribute namespaces as a plain RuntimeException. */
    private fun nextToken(): Int =
        try {
            parser.nextToken()
        } catch (expected: RuntimeException) {
            if (expected.javaClass != RuntimeException::class.java) throw expected
            XmlPullParser.END_DOCUMENT
        }

    /** Counts namespace declarations alongside ordinary attributes in the packet-wide budget. */
    private fun startTagItems(): Int {
        val depth = parser.depth
        val declarations = parser.getNamespaceCount(depth) - parser.getNamespaceCount(depth - 1)
        return 1 + parser.attributeCount + declarations
    }

    /** Stops at the end of the first graph or root, a DTD, or an unresolved text entity. */
    private fun reachedEnd(event: Int): Boolean =
        when (event) {
            XmlPullParser.END_DOCUMENT, XmlPullParser.DOCDECL -> true
            XmlPullParser.END_TAG -> parser.depth == rdfDepth || parser.depth == 1
            XmlPullParser.ENTITY_REF -> parser.text == null
            else -> false
        }

    /** Recognizes the first graph, its descriptions, and their direct PDF/A property elements. */
    private fun startElement() {
        property = null
        val name = parser.name
        val namespace = parser.namespace
        val depth = parser.depth
        when {
            rdfDepth < 0 && namespace == RDF_NAMESPACE && name == "RDF" -> rdfDepth = depth
            depth == rdfDepth + 1 && namespace == RDF_NAMESPACE && name == "Description" -> readDescription()
            depth == descriptionDepth + 1 && namespace == PDFA_NAMESPACE && name in PDFA_VALUES -> {
                property = name
                value.clear()
            }
        }
    }

    /** Collects a property's text within the value limit. */
    private fun appendText() {
        if (property == null) return
        val text = parser.text
        if (text.length > MAX_VALUE_CHARS - value.length) property = null else value.append(text)
    }

    /** Commits a complete text property and releases the description at its closing tag. */
    private fun endElement() {
        property?.let { keep(PDFA_NAMESPACE, it, value.toString()) }
        property = null
        if (parser.depth == descriptionDepth) descriptionDepth = -1
    }

    /** Reads identification attributes from a top-level description. */
    private fun readDescription() {
        descriptionDepth = parser.depth
        for (index in 0 until parser.attributeCount) {
            keep(parser.getAttributeNamespace(index), parser.getAttributeName(index), parser.getAttributeValue(index))
            if (complete) break
        }
    }

    /** Keeps the first allowed value in the PDF/A namespace and stops once the profile is complete. */
    private fun keep(
        uri: String?,
        localName: String?,
        raw: String,
    ) {
        if (uri != PDFA_NAMESPACE || localName == null || localName in found) return
        val candidate = raw.trim()
        if (PDFA_VALUES[localName]?.matches(candidate) != true) return
        found[localName] = candidate
        val needed = if (found["part"] == "4") PDFA_VALUES.size else PDFA_VALUES.size - 1
        complete = "part" in found && "conformance" in found && found.size >= needed
    }
}

/**
 * The packet as text: UTF-16 when a byte order mark or a NUL beside the first `<` says so, otherwise UTF-8, without
 * the byte order mark and leading white space. Normalize literal XML line endings here because the pull parser
 * returns raw line endings in CDATA. The markup check and the parser read this same text.
 */
private fun packetText(packet: ByteArray): String {
    val first = packet.getOrElse(0) { 0 }.toInt() and BYTE_MASK
    val second = packet.getOrElse(1) { 0 }.toInt() and BYTE_MASK
    val charset = UTF_16_LEADS[(first shl Byte.SIZE_BITS) or second] ?: Charsets.UTF_8
    return String(packet, charset)
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .removePrefix("\uFEFF")
        .trimStart { it in LEADING_SPACE }
}

/**
 * Excludes unsupported declarations and oversized tags before the platform parser can buffer them. Passing the
 * preceding prefix lets the parser keep complete PDF/A fields it reaches before the limit.
 */
private fun boundedPacketLength(text: String): Int {
    var markup = text.indexOf('<')
    while (markup >= 0) {
        val end = markupEnd(text, markup)
        if (end < 0) break
        markup = text.indexOf('<', end)
    }
    return if (markup < 0) text.length else markup
}

/** Skips opaque markup by its delimiter and bounds tag and XML declaration attributes. */
private fun markupEnd(
    text: String,
    start: Int,
): Int =
    when {
        text.startsWith("<!--", start) -> pastEnd(text, start, "<!--", "-->")
        text.startsWith("<![CDATA[", start) -> pastEnd(text, start, "<![CDATA[", "]]>")
        text.startsWith("<?xml ", start, ignoreCase = true) -> boundedTagEnd(text, start, "?>")
        text.startsWith("<?", start) -> pastEnd(text, start, "<?", "?>")
        text.startsWith("<!", start) -> -1
        else -> boundedTagEnd(text, start, ">")
    }

/** Counts raw assignments outside quotes so the limit includes namespace declarations. */
private fun boundedTagEnd(
    text: String,
    start: Int,
    close: String,
): Int {
    var quote: Char? = null
    var attributes = 0
    for (index in start + 1 until text.length) {
        val character = text[index]
        if (quote == null && text.startsWith(close, index)) return index + close.length
        when {
            quote != null -> if (character == quote) quote = null
            character == '\'' || character == '"' -> quote = character
            character == '=' -> attributes++
        }
        if (character == '<' || attributes > MAX_TAG_ATTRIBUTES) break
    }
    return -1
}

/** The index just past the [close] that ends the construct [open] starts at [from], or -1 when it never closes. */
private fun pastEnd(
    text: String,
    from: Int,
    open: String,
    close: String,
): Int = text.indexOf(close, from + open.length).let { if (it < 0) it else it + close.length }

/**
 * Reads PDF/A identification with Android's pull parser, which avoids the native SAX parser's JNI references.
 * Refuses DTDs before parsing and keeps values read before a parse error or a processing limit.
 * Android can tolerate unresolved references in attribute values in token mode. Kept PDF/A values still have
 * to match their allowlists.
 */
private fun pdfaIdentification(packet: ByteArray): Map<String, String> {
    val text = packetText(packet)
    val limit = boundedPacketLength(text)
    if (limit == 0) return emptyMap()
    val reader = PdfaIdentificationReader()
    try {
        text.substring(0, limit).reader().use(reader::read)
    } catch (_: XmlPullParserException) {
        // Malformed XML: keep what was read.
    } catch (_: IOException) {
        // Not expected from in-memory text: keep what was read.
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
