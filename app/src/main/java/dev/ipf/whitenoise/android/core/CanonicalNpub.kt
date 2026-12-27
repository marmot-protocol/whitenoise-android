package dev.ipf.whitenoise.android.core

import dev.ipf.whitenoise.android.core.nostr.toHex
import java.util.Locale

internal const val NPUB_PREFIX = "npub1"
private const val NPUB_LENGTH = 63
private const val BECH32_CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
private const val NPUB_HRP = "npub"
private const val NPUB_KEY_BYTES = 32
private const val BECH32_CHECKSUM_LENGTH = 6
private const val BECH32_PAYLOAD_GROUPS = 52
private const val BECH32_GROUP_BITS = 5
private const val BECH32_GROUP_MASK = 31
private const val BECH32_HRP_HIGH_SHIFT = 5
private const val BECH32_POLYMOD_TOP_SHIFT = 25
private const val BECH32_POLYMOD_MASK = 0x1ffffff
private const val BECH32_ACCUMULATOR_MASK = 0xfff
private const val BYTE_MASK = 0xff
private const val MIN_ABBREVIATION_HEAD = 8
private const val MIN_ABBREVIATION_TAIL = 4
private val ELLIPSIS_PATTERN = Regex("…|\\.\\.\\.")
private val BECH32_GENERATORS = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)

/**
 * True only for a complete lowercase bech32 npub: the right length and alphabet, a valid checksum, and a payload that
 * decodes to exactly 32 bytes with zero padding bits. A middle-ellipsized, grouped or corrupted label never qualifies,
 * so a string that is not a real key can never establish the identity a copy hands out (#3565).
 */
internal fun isCanonicalNpub(value: String): Boolean = canonicalNpubBytes(value) != null

/**
 * True for a single-case (all-lowercase or all-uppercase) checksum-valid npub, suitable for
 * synchronous clipboard paste admission without crossing the FFI on Main.
 */
internal fun isValidPastedNpub(value: String): Boolean {
    val lower = value.lowercase(Locale.ROOT)
    val singleCase = value == lower || value == value.uppercase(Locale.ROOT)
    return singleCase && isCanonicalNpub(lower)
}

/** Returns the public key for a canonical npub, or null when the string is not a valid npub. */
internal fun canonicalNpubHex(value: String): String? = canonicalNpubBytes(value)?.toHex()

/** Encodes a 64-character lowercase/uppercase hex public key into its canonical bech32 npub, or null if invalid. */
internal fun canonicalNpubFromHex(hex: String): String? {
    val normalized = hex.trim().lowercase(Locale.ROOT)
    val isHex =
        normalized.length == NPUB_KEY_BYTES * 2 &&
            normalized.all { it in '0'..'9' || it in 'a'..'f' }
    if (!isHex) return null
    val bytes =
        List(NPUB_KEY_BYTES) { index ->
            normalized.substring(index * 2, index * 2 + 2).toInt(HEX_RADIX)
        }
    val data = bytesToFiveBitGroups(bytes)
    val polymod = bech32Polymod(bech32HrpExpand(NPUB_HRP) + data + List(BECH32_CHECKSUM_LENGTH) { 0 }) xor 1
    val checksum =
        List(BECH32_CHECKSUM_LENGTH) { index ->
            (polymod ushr (BECH32_GROUP_BITS * (BECH32_CHECKSUM_LENGTH - 1 - index))) and BECH32_GROUP_MASK
        }
    return buildString(NPUB_LENGTH) {
        append(NPUB_PREFIX)
        (data + checksum).forEach { append(BECH32_CHARSET[it]) }
    }
}

private const val HEX_RADIX = 16

private fun canonicalNpubBytes(value: String): ByteArray? {
    val wellFormed =
        value.length == NPUB_LENGTH &&
            value.startsWith(NPUB_PREFIX) &&
            value.drop(NPUB_PREFIX.length).all { it in BECH32_CHARSET }
    if (!wellFormed) return null
    val groups = value.drop(NPUB_PREFIX.length).map(BECH32_CHARSET::indexOf)
    return if (bech32Polymod(bech32HrpExpand(NPUB_HRP) + groups) == 1) {
        fiveBitGroupsToBytes(groups.dropLast(BECH32_CHECKSUM_LENGTH))?.takeIf { it.size == NPUB_KEY_BYTES }
    } else {
        null
    }
}

/** BIP-173 human-readable-part expansion used by the checksum. */
private fun bech32HrpExpand(hrp: String): List<Int> {
    val high = hrp.map { it.code shr BECH32_HRP_HIGH_SHIFT }
    val low = hrp.map { it.code and BECH32_GROUP_MASK }
    return high + 0 + low
}

/** BIP-173 checksum polynomial; a valid string yields 1. */
private fun bech32Polymod(values: List<Int>): Int {
    var checksum = 1
    for (value in values) {
        val top = checksum ushr BECH32_POLYMOD_TOP_SHIFT
        checksum = ((checksum and BECH32_POLYMOD_MASK) shl BECH32_GROUP_BITS) xor value
        BECH32_GENERATORS.forEachIndexed { bit, generator ->
            if ((top shr bit) and 1 == 1) checksum = checksum xor generator
        }
    }
    return checksum
}

/**
 * BIP-173 `convertbits(5, 8, pad = false)`: the five-bit [groups] as bytes, or null when the leftover padding is a
 * whole group or holds a nonzero bit.
 */
private fun fiveBitGroupsToBytes(groups: List<Int>): ByteArray? {
    var accumulator = 0
    var bits = 0
    val bytes = ArrayList<Byte>()
    for (group in groups) {
        accumulator = ((accumulator shl BECH32_GROUP_BITS) or group) and BECH32_ACCUMULATOR_MASK
        bits += BECH32_GROUP_BITS
        while (bits >= Byte.SIZE_BITS) {
            bits -= Byte.SIZE_BITS
            bytes += ((accumulator shr bits) and BYTE_MASK).toByte()
        }
    }
    val cleanPadding = bits < BECH32_GROUP_BITS && ((accumulator shl (Byte.SIZE_BITS - bits)) and BYTE_MASK) == 0
    return bytes.toByteArray().takeIf { cleanPadding }
}

/** BIP-173 `convertbits(8, 5, pad = true)` for encoding a 32-byte public key. */
private fun bytesToFiveBitGroups(bytes: List<Int>): List<Int> {
    var accumulator = 0
    var bits = 0
    val groups = ArrayList<Int>(BECH32_PAYLOAD_GROUPS)
    for (byte in bytes) {
        accumulator = ((accumulator shl Byte.SIZE_BITS) or byte) and BECH32_ACCUMULATOR_MASK
        bits += Byte.SIZE_BITS
        while (bits >= BECH32_GROUP_BITS) {
            bits -= BECH32_GROUP_BITS
            groups += (accumulator ushr bits) and BECH32_GROUP_MASK
        }
    }
    if (bits > 0) {
        groups += (accumulator shl (BECH32_GROUP_BITS - bits)) and BECH32_GROUP_MASK
    }
    return groups
}

/**
 * True when [name] is [npub] itself or an abbreviation of exactly that key, such as `npub1abcdefg…wxyz`, rather than
 * a person's name. Only this key's own beginning and end qualify, so a human name that merely starts with `npub1`,
 * or a short nickname with an ellipsis, keeps its place as a name (#3565, #4480).
 */
internal fun isPublicKeyLabel(
    name: String,
    npub: String,
): Boolean {
    val value = name.trim()
    val parts = value.split(ELLIPSIS_PATTERN)
    val abbreviation =
        parts.size == 2 &&
            parts[0].length >= MIN_ABBREVIATION_HEAD &&
            parts[1].length >= MIN_ABBREVIATION_TAIL &&
            parts[0].startsWith(NPUB_PREFIX) &&
            npub.startsWith(parts[0]) &&
            npub.endsWith(parts[1])
    return npub.isNotBlank() && value.isNotEmpty() && (value == npub || abbreviation)
}
