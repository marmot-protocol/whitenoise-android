@file:Suppress("MagicNumber") // Byte offsets and field sizes follow ICC.1-2022-05 (Section 7.2, 7.3, Annex B.4).

package dev.ipf.whitenoise.android.media

import kotlin.math.min

private const val JPEG_ICC_PREFIX = "ICC_PROFILE\u0000"
private const val JPEG_ICC_CHUNK_HEADER_BYTES = 14
private const val JPEG_ICC_SEQ_OFFSET = 12
private const val JPEG_ICC_TOTAL_OFFSET = 13
private const val JPEG_ICC_MAX_CHUNKS = 255
private const val ICC_HEADER_BYTES = 128
private const val ICC_TAG_COUNT_BYTES = 4
private const val ICC_MIN_PROFILE_BYTES = ICC_HEADER_BYTES + ICC_TAG_COUNT_BYTES
private const val ICC_MAX_PROFILE_BYTES = 4 * 1024 * 1024
private const val ICC_TAG_ENTRY_BYTES = 12
private const val ICC_MAX_TAG_COUNT = 512L
private const val ICC_MIN_TAG_ELEMENT_BYTES = 8L
private const val ICC_VERSION_MAJOR_OFFSET = 8
private const val ICC_VERSION_MIN_MAJOR = 2
private const val ICC_VERSION_MAX_MAJOR = 5
private const val ICC_VERSION_RESERVED_START = 10
private const val ICC_VERSION_RESERVED_END = 12
private const val ICC_CLASS_OFFSET = 12
private const val ICC_COLOR_SPACE_OFFSET = 16
private const val ICC_PCS_OFFSET = 20
private const val ICC_SIGNATURE_OFFSET = 36
private const val ICC_RENDERING_INTENT_OFFSET = 64
private const val ICC_MAX_RENDERING_INTENT = 3L
private const val ICC_RESERVED_START = 100
private const val ICC_RESERVED_END = 128
private const val ICC_PRINTABLE_ASCII_MIN = 0x20
private const val ICC_PRINTABLE_ASCII_MAX = 0x7e

private val ICC_DEVICE_CLASSES = setOf("scnr", "mntr", "prtr", "link", "spac", "abst", "nmcl")
private val ICC_PCS_SPACES = setOf("XYZ ", "Lab ")
private val ICC_COLOR_SPACES =
    setOf(
        "XYZ ",
        "Lab ",
        "Luv ",
        "YCbr",
        "Yxy ",
        "RGB ",
        "GRAY",
        "HSV ",
        "HLS ",
        "CMYK",
        "CMY ",
        "2CLR",
        "3CLR",
        "4CLR",
        "5CLR",
        "6CLR",
        "7CLR",
        "8CLR",
        "9CLR",
        "ACLR",
        "BCLR",
        "CCLR",
        "DCLR",
        "ECLR",
        "FCLR",
    )

/** One framed `ICC_PROFILE\0` JPEG APP2 chunk (ICC.1-2022-05 Annex B.4). */
internal data class JpegIccChunk(
    val seqNo: Int,
    val totalCount: Int,
    val dataStart: Int,
    val dataLength: Int,
)

/** Parses an APP2 segment's `ICC_PROFILE\0` + sequence/count header, or returns null when not a framed ICC chunk. */
@Suppress("ReturnCount")
internal fun parseJpegIccChunkHeader(
    readByte: (Int) -> Int,
    payloadStart: Int,
    payloadLength: Int,
): JpegIccChunk? {
    if (payloadLength <= JPEG_ICC_CHUNK_HEADER_BYTES) return null
    for (index in JPEG_ICC_PREFIX.indices) {
        if (readByte(payloadStart + index) != JPEG_ICC_PREFIX[index].code) return null
    }
    val seqNo = readByte(payloadStart + JPEG_ICC_SEQ_OFFSET)
    val totalCount = readByte(payloadStart + JPEG_ICC_TOTAL_OFFSET)
    if (totalCount !in 1..JPEG_ICC_MAX_CHUNKS || seqNo !in 1..totalCount) return null
    return JpegIccChunk(
        seqNo = seqNo,
        totalCount = totalCount,
        dataStart = payloadStart + JPEG_ICC_CHUNK_HEADER_BYTES,
        dataLength = payloadLength - JPEG_ICC_CHUNK_HEADER_BYTES,
    )
}

/**
 * Reassembles all APP2 ICC chunks in sequence order `1..totalCount` (rejecting missing, duplicate, or
 * mismatched-count chunks) and validates the assembled ICC profile structure per ICC.1-2022-05 (#5133).
 */
@Suppress("ReturnCount")
internal fun isValidAssembledJpegIccProfile(
    chunks: List<JpegIccChunk>,
    copySlice: (start: Int, length: Int, dest: ByteArray, destOffset: Int) -> Unit,
): Boolean {
    if (chunks.isEmpty()) return false
    val total = chunks.first().totalCount
    if (chunks.size != total) return false
    val ordered = arrayOfNulls<JpegIccChunk>(total)
    var totalBytes = 0L
    for (chunk in chunks) {
        if (chunk.totalCount != total || chunk.seqNo !in 1..total) return false
        val slot = chunk.seqNo - 1
        if (ordered[slot] != null) return false
        ordered[slot] = chunk
        totalBytes += chunk.dataLength.toLong()
        if (totalBytes > ICC_MAX_PROFILE_BYTES) return false
    }
    if (totalBytes < ICC_MIN_PROFILE_BYTES) return false
    val profile = ByteArray(totalBytes.toInt())
    var offset = 0
    for (slot in 0 until total) {
        val chunk = ordered[slot] ?: return false
        copySlice(chunk.dataStart, chunk.dataLength, profile, offset)
        offset += chunk.dataLength
    }
    return isValidIccProfileBytes(profile)
}

/**
 * Validates an assembled ICC profile against ICC.1-2022-05 Sections 7.2, 7.3, and 10: exact declared size,
 * `acsp` signature, version, device class, colour space/PCS, rendering intent, zeroed reserved header bytes,
 * unique aligned tag entries with zeroed type reserved bytes, and gap-free tag data coverage so unreferenced
 * bytes cannot be smuggled between or after tags.
 */
@Suppress("ReturnCount")
internal fun isValidIccProfileBytes(profile: ByteArray): Boolean {
    if (profile.size < ICC_MIN_PROFILE_BYTES || profile.size > ICC_MAX_PROFILE_BYTES) return false
    if (!hasValidIccHeader(profile)) return false
    return hasValidIccTagTable(profile)
}

@Suppress("CyclomaticComplexMethod", "ReturnCount")
private fun hasValidIccHeader(profile: ByteArray): Boolean {
    if (u32be(profile, 0) != profile.size.toLong()) return false
    if (u8(profile, ICC_VERSION_MAJOR_OFFSET) !in ICC_VERSION_MIN_MAJOR..ICC_VERSION_MAX_MAJOR) return false
    for (i in ICC_VERSION_RESERVED_START until ICC_VERSION_RESERVED_END) {
        if (profile[i].toInt() != 0) return false
    }
    if (!asciiEquals(profile, ICC_SIGNATURE_OFFSET, "acsp")) return false
    val deviceClass = ascii(profile, ICC_CLASS_OFFSET, 4)
    if (deviceClass !in ICC_DEVICE_CLASSES) return false
    val dataSpace = ascii(profile, ICC_COLOR_SPACE_OFFSET, 4)
    if (dataSpace !in ICC_COLOR_SPACES) return false
    val pcs = ascii(profile, ICC_PCS_OFFSET, 4)
    val validPcs = if (deviceClass == "link") pcs in ICC_COLOR_SPACES else pcs in ICC_PCS_SPACES
    if (!validPcs) return false
    if (u32be(profile, ICC_RENDERING_INTENT_OFFSET) > ICC_MAX_RENDERING_INTENT) return false
    for (i in ICC_RESERVED_START until ICC_RESERVED_END) {
        if (profile[i].toInt() != 0) return false
    }
    return true
}

@Suppress("CyclomaticComplexMethod", "ReturnCount")
private fun hasValidIccTagTable(profile: ByteArray): Boolean {
    val tagCountLong = u32be(profile, ICC_HEADER_BYTES)
    if (tagCountLong < 1L || tagCountLong > ICC_MAX_TAG_COUNT) return false
    val tagCount = tagCountLong.toInt()
    val tagTableEndLong = ICC_MIN_PROFILE_BYTES.toLong() + tagCountLong * ICC_TAG_ENTRY_BYTES.toLong()
    if (tagTableEndLong > profile.size.toLong()) return false
    val tagTableEnd = tagTableEndLong.toInt()
    val seenTags = HashSet<String>(tagCount)
    val intervals = ArrayList<Pair<Int, Int>>(tagCount)
    for (index in 0 until tagCount) {
        val entryOffset = ICC_MIN_PROFILE_BYTES + index * ICC_TAG_ENTRY_BYTES
        if (!isPrintableAsciiFourCc(profile, entryOffset)) return false
        val tagSig = ascii(profile, entryOffset, 4)
        if (!seenTags.add(tagSig)) return false
        val dataOffset = u32be(profile, entryOffset + 4)
        val dataSize = u32be(profile, entryOffset + 8)
        if (dataOffset < tagTableEndLong || (dataOffset and 3L) != 0L) return false
        if (dataSize < ICC_MIN_TAG_ELEMENT_BYTES || dataOffset + dataSize > profile.size.toLong()) return false
        val start = dataOffset.toInt()
        if (!hasValidIccTagElementHeader(profile, start)) return false
        val paddedEnd = min(profile.size.toLong(), (dataOffset + dataSize + 3L) and 3L.inv()).toInt()
        intervals.add(start to paddedEnd)
    }
    return coversTagDataWithoutGaps(intervals, tagTableEnd, profile.size)
}

private fun hasValidIccTagElementHeader(
    profile: ByteArray,
    offset: Int,
): Boolean {
    if (!isPrintableAsciiFourCc(profile, offset)) return false
    for (i in 4 until 8) {
        if (profile[offset + i].toInt() != 0) return false
    }
    return true
}

private fun isPrintableAsciiFourCc(
    bytes: ByteArray,
    offset: Int,
): Boolean {
    for (i in 0 until 4) {
        val ch = u8(bytes, offset + i)
        if (ch !in ICC_PRINTABLE_ASCII_MIN..ICC_PRINTABLE_ASCII_MAX) return false
    }
    return true
}

private fun coversTagDataWithoutGaps(
    intervals: List<Pair<Int, Int>>,
    tagTableEnd: Int,
    profileSize: Int,
): Boolean {
    val sorted = intervals.sortedBy { it.first }
    var cursor = tagTableEnd
    for ((start, end) in sorted) {
        if (start > cursor) return false
        if (end > cursor) cursor = end
    }
    return cursor == profileSize
}
