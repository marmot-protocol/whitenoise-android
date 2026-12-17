package dev.ipf.whitenoise.android.media.pdf

import dev.ipf.whitenoise.android.media.JpegIccChunk
import dev.ipf.whitenoise.android.media.isValidAssembledJpegIccProfile
import dev.ipf.whitenoise.android.media.parseJpegIccChunkHeader

private const val MARKER = 0xFF
private const val SOI = 0xD8
private const val SOS = 0xDA
private const val EOI = 0xD9
private const val RST0 = 0xD0
private const val RST7 = 0xD7
private const val DQT = 0xDB
private const val DHT = 0xC4
private const val DRI = 0xDD
private const val SOF_FIRST = 0xC0
private const val SOF_LAST = 0xCF
private const val JPG_RESERVED = 0xC8
private const val DAC = 0xCC
private const val APP0 = 0xE0
private const val APP2 = 0xE2
private const val APP14 = 0xEE
private const val APP15 = 0xEF
private const val JPG0 = 0xF0
private const val JPG13 = 0xFD
private const val COM = 0xFE
private const val SEGMENT_HEADER = 4
private const val LENGTH_SHIFT = 8
private const val JFIF_STANDARD_PAYLOAD_BYTES = 14
private const val JFIF_THUMBNAIL_DIMENSIONS_OFFSET = 12
private const val ADOBE_APP14_PAYLOAD_BYTES = 12
private val KEPT_STRUCTURAL_MARKERS = setOf(DQT, DHT, DRI, SOS)
private val NON_SOF_C_MARKERS = setOf(DHT, JPG_RESERVED, DAC)

/**
 * Whether [dict] is a JPEG photo's: any stream with DCT in its filter chain, such as an image or a page `/Thumb`
 * that names no subtype, and an image whose filters cannot be read.
 */
internal fun isPhotoStream(dict: PdfDict): Boolean {
    val filters = dict.filters() ?: return dict.name("Subtype") == "Image"
    return filters.any { it == "DCTDecode" || it == "DCT" }
}

/**
 * Scrubs embedded `/DCTDecode` JPEG streams with a strict allowlist (#5133): preserves only
 * decoding tables (`DQT`/`DHT`/`DRI`), frame headers (`SOF*`), thumbnail-free 14-byte `JFIF\0`
 * APP0, validated `ICC_PROFILE\0` APP2, and 12-byte Adobe APP14 headers. Zeroes payloads of all
 * other APP/COM segments (including non-ICC APP2, non-Adobe APP14, `JFXX\0`/malformed APP0, and
 * JFIF thumbnail dimensions/pixels) and neutralizes `JPG0..JPG13` markers in place so every
 * segment keeps its exact byte length. Unknown non-rendering markers fail closed.
 */
internal object PdfJpegMetadata {
    /**
     * Adds zeroing edits for the JPEG in [start] until [end] to [plan], walking every segment through EOI, including
     * those between scans. Returns false when it is malformed, has unknown non-rendering markers, or ends before EOI.
     */
    @Suppress("ReturnCount", "CyclomaticComplexMethod") // One exit per JPEG marker class, in one loop.
    fun plan(
        bytes: PdfBytes,
        start: Int,
        end: Int,
        plan: PdfMetadataPlan,
    ): Boolean {
        if (end - start < 2 || bytes[start] != MARKER || bytes[start + 1] != SOI) return false
        var position = start + 2
        var imageIccCandidates: MutableList<PendingIccSegment>? = null
        while (position + 2 <= end) {
            if (bytes[position] != MARKER) return false
            val marker = bytes[position + 1]
            when {
                marker == MARKER -> position++
                marker == EOI -> {
                    finalizeImageIccSegments(bytes, imageIccCandidates, plan)
                    imageIccCandidates = null
                    position += 2
                    if (position == end) return true
                    // MPF and gain-map JPEGs can store another complete image here. Unrecognized tails
                    // (for example motion-photo video) cannot be safely rewritten as a JPEG.
                    if (position + 2 > end || bytes[position] != MARKER || bytes[position + 1] != SOI) return false
                    position += 2
                }
                marker in RST0..RST7 -> position += 2
                position + SEGMENT_HEADER > end -> return false
                else -> {
                    val length = (bytes[position + 2] shl LENGTH_SHIFT) or bytes[position + 3]
                    if (length < 2 || position + 2 + length > end) return false
                    if (marker == APP2) {
                        imageIccCandidates =
                            planApp2(bytes, position + SEGMENT_HEADER, length - 2, imageIccCandidates, plan)
                    } else if (!planSegment(bytes, position, marker, length - 2, plan)) {
                        return false
                    }
                    position += 2 + length
                    if (marker == SOS) position = nextMarker(bytes, position, end)
                }
            }
        }
        return false
    }

    private data class PendingIccSegment(
        val payloadStart: Int,
        val payloadLength: Int,
        val chunk: JpegIccChunk,
    )

    private fun planApp2(
        bytes: PdfBytes,
        payloadStart: Int,
        payloadLength: Int,
        candidates: MutableList<PendingIccSegment>?,
        plan: PdfMetadataPlan,
    ): MutableList<PendingIccSegment>? {
        val chunk = parseJpegIccChunkHeader(bytes::get, payloadStart, payloadLength)
        if (chunk == null) {
            plan.zero(bytes, payloadStart, payloadLength)
            return candidates
        }
        val list = candidates ?: mutableListOf()
        list.add(PendingIccSegment(payloadStart, payloadLength, chunk))
        return list
    }

    /** Retains an image's APP2 ICC chunks only if they assemble into a valid ICC.1 profile; else zeroes all. */
    private fun finalizeImageIccSegments(
        bytes: PdfBytes,
        candidates: List<PendingIccSegment>?,
        plan: PdfMetadataPlan,
    ) {
        if (candidates.isNullOrEmpty()) return
        val valid =
            isValidAssembledJpegIccProfile(candidates.map(PendingIccSegment::chunk)) { s, length, dest, destOffset ->
                for (i in 0 until length) {
                    dest[destOffset + i] = bytes[s + i].toByte()
                }
            }
        if (!valid) {
            candidates.forEach { segment -> plan.zero(bytes, segment.payloadStart, segment.payloadLength) }
        }
    }

    /** Applies the strict allowlist to one non-APP2 length-prefixed JPEG segment; returns false on unknown markers. */
    @Suppress("CyclomaticComplexMethod") // Dispatches each allowed and scrubbed JPEG marker class cleanly.
    private fun planSegment(
        bytes: PdfBytes,
        position: Int,
        marker: Int,
        payloadLength: Int,
        plan: PdfMetadataPlan,
    ): Boolean {
        val payloadStart = position + SEGMENT_HEADER
        return when {
            marker in KEPT_STRUCTURAL_MARKERS || isSofMarker(marker) -> true
            marker == APP0 -> {
                planApp0(bytes, payloadStart, payloadLength, plan)
                true
            }
            marker == APP14 -> {
                if (!isAdobeApp14(bytes, payloadStart, payloadLength)) plan.zero(bytes, payloadStart, payloadLength)
                true
            }
            marker in APP0..APP15 || marker == COM -> {
                plan.zero(bytes, payloadStart, payloadLength)
                true
            }
            marker in JPG0..JPG13 -> {
                plan.fields += PdfMetadataField.PhotoData
                plan.replace(position + 1, byteArrayOf(COM.toByte()))
                plan.zero(bytes, payloadStart, payloadLength)
                true
            }
            else -> false
        }
    }

    /** Preserves thumbnail-free 14-byte JFIF APP0, zeroes JFIF thumbnails/tails, and blanks JFXX/other APP0. */
    private fun planApp0(
        bytes: PdfBytes,
        payloadStart: Int,
        payloadLength: Int,
        plan: PdfMetadataPlan,
    ) {
        val hasJfifHeader =
            payloadLength >= JFIF_STANDARD_PAYLOAD_BYTES && asciiEquals(bytes, payloadStart, "JFIF\u0000")
        if (hasJfifHeader) {
            val thumbnailLength = payloadLength - JFIF_THUMBNAIL_DIMENSIONS_OFFSET
            plan.zero(bytes, payloadStart + JFIF_THUMBNAIL_DIMENSIONS_OFFSET, thumbnailLength)
        } else {
            plan.zero(bytes, payloadStart, payloadLength)
        }
    }

    private fun isSofMarker(marker: Int): Boolean = marker in SOF_FIRST..SOF_LAST && marker !in NON_SOF_C_MARKERS

    private fun isAdobeApp14(
        bytes: PdfBytes,
        payloadStart: Int,
        payloadLength: Int,
    ): Boolean = payloadLength == ADOBE_APP14_PAYLOAD_BYTES && asciiEquals(bytes, payloadStart, "Adobe")

    private fun asciiEquals(
        bytes: PdfBytes,
        offset: Int,
        expected: String,
    ): Boolean {
        for (index in expected.indices) {
            if (bytes[offset + index] != expected[index].code) return false
        }
        return true
    }

    /** The next marker after entropy-coded data from [from]: `FF` not followed by stuffing `00` or a restart. */
    private fun nextMarker(
        bytes: PdfBytes,
        from: Int,
        end: Int,
    ): Int {
        var position = from
        while (position + 1 < end) {
            val next = bytes[position + 1]
            if (bytes[position] == MARKER && endsEntropyData(next)) return position
            position++
        }
        return end
    }

    /** Whether `FF` followed by [next] is a marker rather than stuffing or a restart inside a scan. */
    private fun endsEntropyData(next: Int): Boolean = next != 0 && next != MARKER && next !in RST0..RST7
}
