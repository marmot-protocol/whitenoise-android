@file:Suppress("MagicNumber") // JPEG marker byte codes and fixed header offsets follow ISO/IEC 10918-1.

package dev.ipf.whitenoise.android.media

private const val JFIF_STANDARD_PAYLOAD_BYTES = 14
private const val JFIF_X_THUMBNAIL_OFFSET = 12
private const val JFIF_Y_THUMBNAIL_OFFSET = 13
private const val ADOBE_APP14_PAYLOAD_BYTES = 12
private const val JPEG_MARKER_PREFIX = 0xff
private const val JPEG_SOI = 0xd8
private const val JPEG_EOI = 0xd9
private const val JPEG_SOS = 0xda
private const val JPEG_APP0 = 0xe0
private const val JPEG_APP14 = 0xee
private const val JPEG_DQT = 0xdb
private const val JPEG_DHT = 0xc4
private const val JPEG_DRI = 0xdd
private const val JPEG_RST_FIRST = 0xd0
private const val JPEG_RST_LAST = 0xd7

/**
 * Strict marker allowlist for passthrough JPEGs: accepts only SOI, thumbnail-free 14-byte JFIF
 * APP0, standard 12-byte Adobe APP14, quantization/Huffman/restart/SOF image tables, entropy-coded
 * SOS scan data, and terminal EOI with zero trailing bytes. Any APP0 thumbnail, JFXX extension,
 * ICC profile (which can carry device maker/model tags), or unknown marker fails closed to re-encode.
 */
@Suppress("CyclomaticComplexMethod", "LoopWithTooManyJumpStatements", "ReturnCount")
internal fun hasOnlySafePassthroughJpegSegments(bytes: ByteArray): Boolean {
    if (bytes.size < 4 || jpegByte(bytes, 0) != JPEG_MARKER_PREFIX || jpegByte(bytes, 1) != JPEG_SOI) return false
    var pos = 2
    while (pos < bytes.size) {
        if (jpegByte(bytes, pos) != JPEG_MARKER_PREFIX) return false
        while (pos < bytes.size && jpegByte(bytes, pos) == JPEG_MARKER_PREFIX) pos++
        if (pos >= bytes.size) return false
        val marker = jpegByte(bytes, pos++)
        if (marker == JPEG_EOI) return pos == bytes.size
        if (marker in JPEG_RST_FIRST..JPEG_RST_LAST) continue
        if (pos + 2 > bytes.size) return false
        val length = (jpegByte(bytes, pos) shl 8) or jpegByte(bytes, pos + 1)
        if (length < 2 || pos + length > bytes.size) return false
        val payloadStart = pos + 2
        val payloadLength = length - 2
        if (!isAllowedPassthroughMarker(bytes, marker, payloadStart, payloadLength)) return false
        pos += length
        if (marker == JPEG_SOS) {
            pos = advancePastEntropyScan(bytes, pos)
            if (pos < 0) return false
        }
    }
    return false
}

private fun isAllowedPassthroughMarker(
    bytes: ByteArray,
    marker: Int,
    payloadStart: Int,
    payloadLength: Int,
): Boolean =
    when {
        marker == JPEG_DQT || marker == JPEG_DHT || marker == JPEG_DRI || marker == JPEG_SOS -> true
        isStandardSofMarker(marker) -> true
        marker == JPEG_APP0 -> isThumbnailFreeJfif(bytes, payloadStart, payloadLength)
        marker == JPEG_APP14 -> isStandardAdobeApp14(bytes, payloadStart, payloadLength)
        else -> false
    }

private fun isStandardSofMarker(marker: Int): Boolean {
    val baselineOrExtended = marker in 0xc0..0xc3 || marker in 0xc5..0xc7
    val arithmeticOrLossless = marker in 0xc9..0xcb || marker in 0xcd..0xcf
    return baselineOrExtended || arithmeticOrLossless
}

private fun isThumbnailFreeJfif(
    bytes: ByteArray,
    payloadStart: Int,
    payloadLength: Int,
): Boolean =
    payloadLength == JFIF_STANDARD_PAYLOAD_BYTES &&
        matchesAscii(bytes, payloadStart, "JFIF\u0000") &&
        jpegByte(bytes, payloadStart + JFIF_X_THUMBNAIL_OFFSET) == 0 &&
        jpegByte(bytes, payloadStart + JFIF_Y_THUMBNAIL_OFFSET) == 0

private fun isStandardAdobeApp14(
    bytes: ByteArray,
    payloadStart: Int,
    payloadLength: Int,
): Boolean = payloadLength == ADOBE_APP14_PAYLOAD_BYTES && matchesAscii(bytes, payloadStart, "Adobe")

@Suppress("ReturnCount") // Malformed entropy scan must fail closed immediately.
private fun advancePastEntropyScan(
    bytes: ByteArray,
    scanStart: Int,
): Int {
    var pos = scanStart
    while (pos < bytes.size) {
        if (jpegByte(bytes, pos) != JPEG_MARKER_PREFIX) {
            pos++
            continue
        }
        val markerStart = pos
        while (pos < bytes.size && jpegByte(bytes, pos) == JPEG_MARKER_PREFIX) pos++
        if (pos >= bytes.size) return -1
        val code = jpegByte(bytes, pos)
        if (code == 0 || code in JPEG_RST_FIRST..JPEG_RST_LAST) {
            pos++
        } else {
            return markerStart
        }
    }
    return -1
}

private fun jpegByte(
    bytes: ByteArray,
    index: Int,
): Int = bytes[index].toInt() and JPEG_MARKER_PREFIX

private fun matchesAscii(
    bytes: ByteArray,
    offset: Int,
    expected: String,
): Boolean =
    offset >= 0 &&
        offset + expected.length <= bytes.size &&
        expected.indices.all { idx -> bytes[offset + idx].toInt() == expected[idx].code }
