package dev.ipf.whitenoise.android.core

/**
 * Test-only NIP-19 `npub` decoder. Production decodes profile references through MarmotKit since
 * 0.10.0; JVM tests cannot load the native library, so screens that validate scanned or pasted
 * references script this decoder through the app state's reference-resolver seam.
 */
internal object TestNip19 {
    private const val CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    private const val CHECKSUM_LENGTH = 6
    private const val PUBKEY_BYTES = 32

    /** Hex pubkey for a checksum-valid lower- or upper-case `npub`, or null for anything else. */
    fun npubToHex(reference: String): String? {
        val candidate = reference.trim().removePrefix("nostr:").removePrefix("NOSTR:")
        val singleCase = candidate == candidate.lowercase() || candidate == candidate.uppercase()
        val lower = candidate.lowercase()
        val data = lower.removePrefix("npub1").map { CHARSET.indexOf(it) }
        val wellFormed = singleCase && lower.startsWith("npub1") && data.none { it < 0 } && data.size > CHECKSUM_LENGTH
        val bytes =
            if (wellFormed && bech32Polymod(bech32HrpExpand("npub") + data) == 1) {
                convertBits(data.dropLast(CHECKSUM_LENGTH), fromBits = 5, toBits = 8)
            } else {
                null
            }
        return bytes?.takeIf { it.size == PUBKEY_BYTES }?.joinToString("") { "%02x".format(it) }
    }

    private fun convertBits(
        values: List<Int>,
        fromBits: Int,
        toBits: Int,
    ): List<Int>? {
        var accumulator = 0
        var bits = 0
        val maxValue = (1 shl toBits) - 1
        val result = mutableListOf<Int>()
        for (value in values) {
            accumulator = (accumulator shl fromBits) or value
            bits += fromBits
            while (bits >= toBits) {
                bits -= toBits
                result += (accumulator ushr bits) and maxValue
            }
        }
        if (bits >= fromBits || ((accumulator shl (toBits - bits)) and maxValue) != 0) return null
        return result
    }
}
