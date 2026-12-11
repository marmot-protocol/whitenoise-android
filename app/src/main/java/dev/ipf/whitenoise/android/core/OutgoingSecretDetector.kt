package dev.ipf.whitenoise.android.core

/** Category of accidental private key material detected in outgoing composer text. */
internal enum class OutgoingSecretKind {
    /** Plaintext Nostr private key (`nsec1...`). */
    PrivateKey,

    /** NIP-49 password-encrypted Nostr private key (`ncryptsec1...`). */
    EncryptedPrivateKey,
}

/**
 * Pure detector for Nostr private key material (`nsec1...` and `ncryptsec1...`) in outgoing
 * message drafts. Never logs or returns the matched secret substring.
 */
internal object OutgoingSecretDetector {
    private const val NSEC_PREFIX = "nsec1"
    private const val NCRYPTSEC_PREFIX = "ncryptsec1"
    private const val NSEC_TOTAL_LENGTH = 63
    private const val NSEC_PAYLOAD_BYTES = 32
    private const val BECH32_FROM_BITS = 5
    private const val BECH32_TO_BITS = 8

    // Bech32 alphabet: a-z and 0-9 excluding b, i, o, 1. Matches bare and nostr:-prefixed keys.
    private val NSEC_CANDIDATE =
        Regex("(?i)(?<![a-z0-9])(?:nostr:)?(nsec1[ac-hj-np-z02-9]{58})([a-z0-9]?)")

    // Mirrors IdentityEntryInput's NIP-49 body length bounds (standard v2 is 152 body chars).
    private val NCRYPTSEC_CANDIDATE =
        Regex("(?i)(?<![a-z0-9])(?:nostr:)?(ncryptsec1[ac-hj-np-z02-9]{50,300})(?![a-z0-9])")

    private val MULTIPLE_HORIZONTAL_SPACES = Regex("[ \\t]{2,}")

    /**
     * Returns the highest-risk secret kind present in [text], or null when no secret key is found.
     * Plaintext `nsec1...` takes priority over encrypted `ncryptsec1...`.
     */
    fun detect(text: String): OutgoingSecretKind? {
        if (!mayContainSecret(text)) return null
        return when {
            hasNsec(text) -> OutgoingSecretKind.PrivateKey
            NCRYPTSEC_CANDIDATE.containsMatchIn(text) -> OutgoingSecretKind.EncryptedPrivateKey
            else -> null
        }
    }

    /**
     * Removes every detected secret token (including any leading `nostr:` prefix) from [text],
     * collapsing stray spaces left behind so the remaining draft stays readable.
     */
    fun stripSecrets(text: String): String {
        val ranges = if (mayContainSecret(text)) secretRanges(text) else emptyList()
        if (ranges.isEmpty()) return text
        val stripped =
            buildString(text.length) {
                var cursor = 0
                for (range in ranges) {
                    if (range.first > cursor) append(text, cursor, range.first)
                    cursor = maxOf(cursor, range.last + 1)
                }
                if (cursor < text.length) append(text, cursor, text.length)
            }
        return normalizeStrippedText(stripped)
    }

    private fun mayContainSecret(text: String): Boolean =
        text.contains(NSEC_PREFIX, ignoreCase = true) ||
            text.contains(NCRYPTSEC_PREFIX, ignoreCase = true)

    private fun hasNsec(text: String): Boolean = NSEC_CANDIDATE.findAll(text).any(::isValidNsecMatch)

    private fun isValidNsecMatch(match: MatchResult): Boolean {
        val trailing = match.groupValues[2]
        if (trailing.isEmpty()) return true
        return isChecksumValidNsec(match.groupValues[1])
    }

    private fun isChecksumValidNsec(candidate: String): Boolean {
        val decoded =
            candidate
                .takeIf { it.length == NSEC_TOTAL_LENGTH }
                ?.let { NostrBech32Codec.decode(it.lowercase()) }
                ?.takeIf { it.hrp == "nsec" }
        val bytes =
            decoded?.let {
                NostrBech32Codec.convertBits(
                    values = it.data,
                    fromBits = BECH32_FROM_BITS,
                    toBits = BECH32_TO_BITS,
                    pad = false,
                )
            }
        return bytes?.size == NSEC_PAYLOAD_BYTES
    }

    private fun secretRanges(text: String): List<IntRange> {
        val matches = mutableListOf<IntRange>()
        for (match in NSEC_CANDIDATE.findAll(text)) {
            if (isValidNsecMatch(match)) {
                val endExclusive = match.range.last + 1 - match.groupValues[2].length
                matches += match.range.first until endExclusive
            }
        }
        for (match in NCRYPTSEC_CANDIDATE.findAll(text)) {
            matches += match.range
        }
        return matches.sortedBy { it.first }
    }

    private fun normalizeStrippedText(text: String): String {
        if (text.isBlank()) return ""
        return text
            .lines()
            .joinToString("\n") { line ->
                MULTIPLE_HORIZONTAL_SPACES.replace(line, " ").trim()
            }.trim()
    }
}
