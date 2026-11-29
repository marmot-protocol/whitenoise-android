package dev.ipf.whitenoise.android.media.pdf

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory

private const val PDFA_NAMESPACE = "http://www.aiim.org/pdfa/ns/id/"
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

/**
 * The PDF/A identification in [text], read by namespace URI and local name, so an alternate prefix bound to the
 * PDF/A namespace counts and a `pdfaid` prefix bound elsewhere does not. The first well-formed value of each property
 * wins, in attribute or element form. A packet that declares a DTD yields nothing, so no entity is expanded or
 * fetched; malformed XML keeps what was read before the error.
 */
private fun pdfaIdentification(text: String): Map<String, String> {
    val found = mutableMapOf<String, String>()
    if (text.contains("<!DOCTYPE", ignoreCase = true) || text.contains("<!ENTITY", ignoreCase = true)) return found
    val handler =
        object : DefaultHandler() {
            private var property: String? = null
            private val value = StringBuilder()

            override fun startElement(
                uri: String?,
                localName: String?,
                qName: String?,
                attributes: Attributes,
            ) {
                property = null
                for (index in 0 until attributes.length) {
                    keep(attributes.getURI(index), attributes.getLocalName(index), attributes.getValue(index))
                }
                if (uri == PDFA_NAMESPACE && localName in PDFA_VALUES) {
                    property = localName
                    value.clear()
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
            }

            override fun resolveEntity(
                publicId: String?,
                systemId: String?,
            ): InputSource = throw SAXException("External entities are not read")

            private fun keep(
                uri: String?,
                localName: String?,
                raw: String,
            ) {
                if (uri != PDFA_NAMESPACE || localName == null || localName in found) return
                val candidate = raw.trim()
                if (PDFA_VALUES[localName]?.matches(candidate) == true) found[localName] = candidate
            }
        }
    // Malformed XML ends the read; the identification read before the error is kept.
    runCatching {
        SAXParserFactory
            .newInstance()
            .apply { isNamespaceAware = true }
            .newSAXParser()
            .parse(InputSource(StringReader(text)), handler)
    }
    return found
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
            val found = pdfaIdentification(String(original, Charsets.UTF_8).removePrefix("\uFEFF").trimStart())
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
