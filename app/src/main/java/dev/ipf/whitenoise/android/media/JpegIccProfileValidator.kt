@file:Suppress("MagicNumber", "TooManyFunctions") // ICC.1-2022-05 (Section 7.2, 7.3, 8, 10, Annex B.4) validator.

package dev.ipf.whitenoise.android.media

import kotlin.math.abs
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

private const val ICC_XYZ_TAG_BYTES = 20
private const val ICC_CURV_HEADER_BYTES = 12
private const val ICC_PARA_HEADER_BYTES = 12
private const val ICC_LUT8_HEADER_BYTES = 48
private const val ICC_LUT16_HEADER_BYTES = 52
private const val ICC_LUT_AB_HEADER_BYTES = 32
private const val ICC_LUT_AB_MATRIX_BYTES = 48
private const val ICC_LUT_AB_CLUT_HEADER_BYTES = 20
private const val ICC_LUT16_MIN_ENTRIES = 2
private const val ICC_LUT16_MAX_ENTRIES = 4096
private const val ICC_PCS_CHANNELS = 3
private const val ICC_MIN_GRID_POINTS = 2
private const val ICC_FIXED_16_SCALE = 65536.0
private const val ICC_MATRIX_DET_EPSILON = 1e-6

// Image color-space profile classes per ICC.1-2022-05 Section 7.2.5 and PDF ISO 32000-1 Table 66.
private val ICC_DEVICE_CLASSES = setOf("scnr", "mntr", "prtr", "spac")
private val ICC_PCS_SPACES = setOf("XYZ ", "Lab ")
private val ICC_PARA_PARAM_COUNTS = intArrayOf(1, 3, 4, 5, 7)
private val ICC_COLOR_SPACE_CHANNELS =
    mapOf(
        "XYZ " to 3,
        "Lab " to 3,
        "Luv " to 3,
        "YCbr" to 3,
        "Yxy " to 3,
        "RGB " to 3,
        "GRAY" to 1,
        "HSV " to 3,
        "HLS " to 3,
        "CMYK" to 4,
        "CMY " to 3,
        "2CLR" to 2,
        "3CLR" to 3,
        "4CLR" to 4,
        "5CLR" to 5,
        "6CLR" to 6,
        "7CLR" to 7,
        "8CLR" to 8,
        "9CLR" to 9,
        "ACLR" to 10,
        "BCLR" to 11,
        "CCLR" to 12,
        "DCLR" to 13,
        "ECLR" to 14,
        "FCLR" to 15,
    )

private data class IccTagSlice(
    val offset: Int,
    val size: Int,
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
 * Validates an assembled ICC profile against ICC.1-2022-05 Sections 7.2, 7.3, 8, and 10: exact declared size,
 * `acsp` signature, version, image color-space class, colour space/PCS, rendering intent, zeroed reserved header
 * bytes, unique aligned tag entries with gap-free tag data coverage, and valid required color-transform tags.
 */
@Suppress("ReturnCount")
internal fun isValidIccProfileBytes(profile: ByteArray): Boolean {
    if (profile.size < ICC_MIN_PROFILE_BYTES || profile.size > ICC_MAX_PROFILE_BYTES) return false
    if (!hasValidIccHeader(profile)) return false
    val tags = parseValidIccTagTable(profile) ?: return false
    return hasValidColorTransformTags(profile, tags)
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
    if (dataSpace !in ICC_COLOR_SPACE_CHANNELS) return false
    val pcs = ascii(profile, ICC_PCS_OFFSET, 4)
    if (pcs !in ICC_PCS_SPACES) return false
    if (u32be(profile, ICC_RENDERING_INTENT_OFFSET) > ICC_MAX_RENDERING_INTENT) return false
    for (i in ICC_RESERVED_START until ICC_RESERVED_END) {
        if (profile[i].toInt() != 0) return false
    }
    return true
}

@Suppress("CyclomaticComplexMethod", "ReturnCount")
private fun parseValidIccTagTable(profile: ByteArray): Map<String, IccTagSlice>? {
    val tagCountLong = u32be(profile, ICC_HEADER_BYTES)
    if (tagCountLong < 1L || tagCountLong > ICC_MAX_TAG_COUNT) return null
    val tagCount = tagCountLong.toInt()
    val tagTableEndLong = ICC_MIN_PROFILE_BYTES.toLong() + tagCountLong * ICC_TAG_ENTRY_BYTES.toLong()
    if (tagTableEndLong > profile.size.toLong()) return null
    val tagTableEnd = tagTableEndLong.toInt()
    val tags = HashMap<String, IccTagSlice>(tagCount)
    val slices = ArrayList<IccTagSlice>(tagCount)
    for (index in 0 until tagCount) {
        val entryOffset = ICC_MIN_PROFILE_BYTES + index * ICC_TAG_ENTRY_BYTES
        if (!isPrintableAsciiFourCc(profile, entryOffset)) return null
        val tagSig = ascii(profile, entryOffset, 4)
        if (tagSig in tags) return null
        val dataOffset = u32be(profile, entryOffset + 4)
        val dataSize = u32be(profile, entryOffset + 8)
        if (dataOffset < tagTableEndLong || (dataOffset and 3L) != 0L) return null
        if (dataSize < ICC_MIN_TAG_ELEMENT_BYTES || dataOffset + dataSize > profile.size.toLong()) return null
        val start = dataOffset.toInt()
        if (!hasValidIccTagElementHeader(profile, start)) return null
        val slice = IccTagSlice(offset = start, size = dataSize.toInt())
        tags[tagSig] = slice
        slices.add(slice)
    }
    return if (coversTagDataWithoutGapsOrOverlap(slices, tagTableEnd, profile.size)) tags else null
}

/**
 * Requires a valid media white point (`wtpt`) plus valid color-transform tags matching the profile's class
 * and data colour space (ICC.1-2022-05 Section 8).
 */
@Suppress("ReturnCount")
private fun hasValidColorTransformTags(
    profile: ByteArray,
    tags: Map<String, IccTagSlice>,
): Boolean {
    if (!isValidXyzTag(profile, tags["wtpt"], requirePositiveY = true)) return false
    val deviceClass = ascii(profile, ICC_CLASS_OFFSET, 4)
    val dataSpace = ascii(profile, ICC_COLOR_SPACE_OFFSET, 4)
    val pcs = ascii(profile, ICC_PCS_OFFSET, 4)
    val channels = ICC_COLOR_SPACE_CHANNELS[dataSpace] ?: return false
    val hasA2B0 =
        isValidLutTag(profile, tags["A2B0"], expectedIn = channels, expectedOut = ICC_PCS_CHANNELS, isA2B = true)
    val hasB2A0 =
        isValidLutTag(profile, tags["B2A0"], expectedIn = ICC_PCS_CHANNELS, expectedOut = channels, isA2B = false)
    val hasValidLut = hasA2B0 && (deviceClass == "scnr" || hasB2A0)
    return when (dataSpace) {
        "RGB " -> (pcs == "XYZ " && hasValidRgbMatrixTrc(profile, tags)) || hasValidLut
        "GRAY" -> isValidTrcTag(profile, tags["kTRC"]) || hasValidLut
        else -> hasValidLut
    }
}

@Suppress("ReturnCount")
private fun hasValidRgbMatrixTrc(
    profile: ByteArray,
    tags: Map<String, IccTagSlice>,
): Boolean {
    val rXyz = tags["rXYZ"] ?: return false
    val gXyz = tags["gXYZ"] ?: return false
    val bXyz = tags["bXYZ"] ?: return false
    val xyzValid =
        isValidXyzTag(profile, rXyz, requirePositiveY = false) &&
            isValidXyzTag(profile, gXyz, requirePositiveY = false) &&
            isValidXyzTag(profile, bXyz, requirePositiveY = false)
    if (!xyzValid || !hasNonSingularXyzMatrix(profile, rXyz.offset, gXyz.offset, bXyz.offset)) return false
    return isValidTrcTag(profile, tags["rTRC"]) &&
        isValidTrcTag(profile, tags["gTRC"]) &&
        isValidTrcTag(profile, tags["bTRC"])
}

private fun hasNonSingularXyzMatrix(
    profile: ByteArray,
    rOffset: Int,
    gOffset: Int,
    bOffset: Int,
): Boolean {
    val rx = s15Fixed16(profile, rOffset + 8)
    val ry = s15Fixed16(profile, rOffset + 12)
    val rz = s15Fixed16(profile, rOffset + 16)
    val gx = s15Fixed16(profile, gOffset + 8)
    val gy = s15Fixed16(profile, gOffset + 12)
    val gz = s15Fixed16(profile, gOffset + 16)
    val bx = s15Fixed16(profile, bOffset + 8)
    val by = s15Fixed16(profile, bOffset + 12)
    val bz = s15Fixed16(profile, bOffset + 16)
    val det = rx * (gy * bz - gz * by) - gx * (ry * bz - rz * by) + bx * (ry * gz - rz * gy)
    return abs(det) > ICC_MATRIX_DET_EPSILON
}

private fun s15Fixed16(
    profile: ByteArray,
    offset: Int,
): Double = u32be(profile, offset).toInt().toDouble() / ICC_FIXED_16_SCALE

@Suppress("ReturnCount")
private fun isValidXyzTag(
    profile: ByteArray,
    slice: IccTagSlice?,
    requirePositiveY: Boolean,
): Boolean {
    if (slice == null || slice.size != ICC_XYZ_TAG_BYTES) return false
    if (!asciiEquals(profile, slice.offset, "XYZ ")) return false
    return !requirePositiveY || u32be(profile, slice.offset + 12).toInt() > 0
}

@Suppress("ReturnCount")
private fun isValidTrcTag(
    profile: ByteArray,
    slice: IccTagSlice?,
): Boolean {
    if (slice == null) return false
    val curveSize = validCurveByteLength(profile, slice.offset, slice.size) ?: return false
    return curveSize == slice.size
}

/** Validates a `curv` or `para` element starting at [offset] within [availableBytes], returning its exact length. */
@Suppress("ReturnCount")
private fun validCurveByteLength(
    profile: ByteArray,
    offset: Int,
    availableBytes: Int,
): Int? {
    if (availableBytes < ICC_CURV_HEADER_BYTES) return null
    if (!hasValidIccTagElementHeader(profile, offset)) return null
    return when {
        asciiEquals(profile, offset, "curv") -> {
            val count = u32be(profile, offset + 8)
            val maxCount = (availableBytes - ICC_CURV_HEADER_BYTES).toLong() / 2L
            if (count > maxCount) null else ICC_CURV_HEADER_BYTES + (count * 2L).toInt()
        }
        asciiEquals(profile, offset, "para") -> {
            if (u16be(profile, offset + 10) != 0) return null
            val funcType = u16be(profile, offset + 8)
            val paramCount = ICC_PARA_PARAM_COUNTS.getOrNull(funcType) ?: return null
            val expected = ICC_PARA_HEADER_BYTES + paramCount * 4
            if (expected > availableBytes) null else expected
        }
        else -> null
    }
}

private fun isValidLutTag(
    profile: ByteArray,
    slice: IccTagSlice?,
    expectedIn: Int,
    expectedOut: Int,
    isA2B: Boolean,
): Boolean {
    if (slice == null) return false
    return when {
        asciiEquals(profile, slice.offset, "mft1") -> isValidLut8Tag(profile, slice, expectedIn, expectedOut)
        asciiEquals(profile, slice.offset, "mft2") -> isValidLut16Tag(profile, slice, expectedIn, expectedOut)
        asciiEquals(profile, slice.offset, "mAB ") ->
            isA2B && isValidLutABTag(profile, slice, expectedIn, expectedOut, isA2B = true)
        asciiEquals(profile, slice.offset, "mBA ") ->
            !isA2B && isValidLutABTag(profile, slice, expectedIn, expectedOut, isA2B = false)
        else -> false
    }
}

@Suppress("ReturnCount")
private fun isValidLut8Tag(
    profile: ByteArray,
    slice: IccTagSlice,
    expectedIn: Int,
    expectedOut: Int,
): Boolean {
    if (slice.size < ICC_LUT8_HEADER_BYTES) return false
    val o = slice.offset
    val inCh = u8(profile, o + 8)
    val outCh = u8(profile, o + 9)
    val grid = u8(profile, o + 10)
    val validChannels = inCh == expectedIn && outCh == expectedOut
    val validGrid = grid >= ICC_MIN_GRID_POINTS && u8(profile, o + 11) == 0
    if (!validChannels || !validGrid) return false
    val clutCells = safePow(grid, inCh, slice.size.toLong()) ?: return false
    val expected = ICC_LUT8_HEADER_BYTES.toLong() + 256L * inCh + clutCells * outCh + 256L * outCh
    return slice.size.toLong() == expected
}

@Suppress("ReturnCount")
private fun isValidLut16Tag(
    profile: ByteArray,
    slice: IccTagSlice,
    expectedIn: Int,
    expectedOut: Int,
): Boolean {
    if (slice.size < ICC_LUT16_HEADER_BYTES) return false
    val o = slice.offset
    val inCh = u8(profile, o + 8)
    val outCh = u8(profile, o + 9)
    val grid = u8(profile, o + 10)
    val validChannels = inCh == expectedIn && outCh == expectedOut
    val validGrid = grid >= ICC_MIN_GRID_POINTS && u8(profile, o + 11) == 0
    if (!validChannels || !validGrid) return false
    val inEntries = u16be(profile, o + 48)
    val outEntries = u16be(profile, o + 50)
    val validEntries =
        inEntries in ICC_LUT16_MIN_ENTRIES..ICC_LUT16_MAX_ENTRIES &&
            outEntries in ICC_LUT16_MIN_ENTRIES..ICC_LUT16_MAX_ENTRIES
    if (!validEntries) return false
    val clutCells = safePow(grid, inCh, slice.size.toLong()) ?: return false
    val expected =
        ICC_LUT16_HEADER_BYTES.toLong() +
            2L * inEntries * inCh +
            2L * clutCells * outCh +
            2L * outEntries * outCh
    return slice.size.toLong() == expected
}

@Suppress("CyclomaticComplexMethod", "ReturnCount")
private fun isValidLutABTag(
    profile: ByteArray,
    slice: IccTagSlice,
    expectedIn: Int,
    expectedOut: Int,
    isA2B: Boolean,
): Boolean {
    if (slice.size < ICC_LUT_AB_HEADER_BYTES) return false
    val o = slice.offset
    val inCh = u8(profile, o + 8)
    val outCh = u8(profile, o + 9)
    if (inCh != expectedIn || outCh != expectedOut || u16be(profile, o + 10) != 0) return false
    val bOff = u32be(profile, o + 12)
    val matOff = u32be(profile, o + 16)
    val mOff = u32be(profile, o + 20)
    val clutOff = u32be(profile, o + 24)
    val aOff = u32be(profile, o + 28)
    val invalidClut = clutOff == 0L && (aOff != 0L || inCh != outCh)
    val invalidMatrix = (matOff != 0L) != (mOff != 0L)
    if (bOff == 0L || invalidClut || invalidMatrix) return false
    val bCount = if (isA2B) outCh else inCh
    val aCount = if (isA2B) inCh else outCh
    var maxEnd = validCurveSequenceEnd(profile, slice, bOff, bCount) ?: return false
    if (matOff != 0L) {
        if (!isValidSubOffset(matOff, ICC_LUT_AB_MATRIX_BYTES.toLong(), slice.size)) return false
        maxEnd = maxOf(maxEnd, matOff.toInt() + ICC_LUT_AB_MATRIX_BYTES)
    }
    if (mOff != 0L) {
        maxEnd = maxOf(maxEnd, validCurveSequenceEnd(profile, slice, mOff, bCount) ?: return false)
    }
    if (clutOff != 0L) {
        maxEnd = maxOf(maxEnd, validLutABClutEnd(profile, slice, clutOff, inCh, outCh) ?: return false)
    }
    if (aOff != 0L) {
        maxEnd = maxOf(maxEnd, validCurveSequenceEnd(profile, slice, aOff, aCount) ?: return false)
    }
    return slice.size - maxEnd in 0..3
}

private fun isValidSubOffset(
    relOffset: Long,
    minLength: Long,
    tagSize: Int,
): Boolean =
    relOffset >= ICC_LUT_AB_HEADER_BYTES.toLong() &&
        (relOffset and 3L) == 0L &&
        relOffset + minLength <= tagSize.toLong()

@Suppress("ReturnCount")
private fun validCurveSequenceEnd(
    profile: ByteArray,
    slice: IccTagSlice,
    relOffset: Long,
    count: Int,
): Int? {
    if (!isValidSubOffset(relOffset, ICC_CURV_HEADER_BYTES.toLong(), slice.size)) return null
    var cursor = relOffset.toInt()
    for (index in 0 until count) {
        val len = validCurveByteLength(profile, slice.offset + cursor, slice.size - cursor) ?: return null
        val padded = (len + 3) and 3.inv()
        cursor += if (index + 1 < count) padded else len
        if (cursor > slice.size) return null
    }
    return cursor
}

@Suppress("ReturnCount")
private fun validLutABClutEnd(
    profile: ByteArray,
    slice: IccTagSlice,
    relOffset: Long,
    inCh: Int,
    outCh: Int,
): Int? {
    if (!isValidSubOffset(relOffset, ICC_LUT_AB_CLUT_HEADER_BYTES.toLong(), slice.size)) return null
    val start = slice.offset + relOffset.toInt()
    val precision = u8(profile, start + 16)
    if (precision !in 1..2) return null
    if (u8(profile, start + 17) != 0 || u8(profile, start + 18) != 0 || u8(profile, start + 19) != 0) return null
    var cells = 1L
    val limit = slice.size.toLong()
    for (dim in 0 until inCh) {
        val points = u8(profile, start + dim)
        if (points < ICC_MIN_GRID_POINTS || cells > limit / points) return null
        cells *= points
    }
    val endLong = relOffset + ICC_LUT_AB_CLUT_HEADER_BYTES.toLong() + cells * outCh * precision
    return if (endLong <= slice.size.toLong()) endLong.toInt() else null
}

private fun safePow(
    base: Int,
    exp: Int,
    limit: Long,
): Long? {
    var result = 1L
    repeat(exp) {
        if (result > limit / base) return null
        result *= base
    }
    return result
}

private fun hasValidIccTagElementHeader(
    profile: ByteArray,
    offset: Int,
): Boolean = isPrintableAsciiFourCc(profile, offset) && (4 until 8).all { profile[offset + it].toInt() == 0 }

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

private fun coversTagDataWithoutGapsOrOverlap(
    slices: List<IccTagSlice>,
    tagTableEnd: Int,
    profileSize: Int,
): Boolean {
    val distinctRanges =
        slices
            .distinct()
            .map { slice ->
                val rawEnd = slice.offset.toLong() + slice.size.toLong()
                val paddedEnd = min(profileSize.toLong(), (rawEnd + 3L) and 3L.inv())
                slice.offset to paddedEnd.toInt()
            }.sortedBy { it.first }
    var cursor = tagTableEnd
    for ((start, end) in distinctRanges) {
        if (start != cursor) return false
        cursor = end
    }
    return cursor == profileSize
}
