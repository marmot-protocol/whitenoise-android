package dev.ipf.whitenoise.android.core

/** Category of accidental private key material detected in outgoing composer text. */
internal enum class OutgoingSecretKind {
    /** Plaintext Nostr private key (`nsec1...`). */
    PrivateKey,

    /** NIP-49 password-encrypted Nostr private key (`ncryptsec1...`). */
    EncryptedPrivateKey,
}

/**
 * Stopgap Android-side detector for Nostr private key material (`nsec1...` and `ncryptsec1...`)
 * in outgoing text until MarmotKit exposes the shared MDK detector (marmot-protocol/mdk#4252).
 * Never logs or returns the matched secret substring.
 */
internal object OutgoingSecretDetector {
    private const val NSEC_PREFIX = "nsec1"
    private const val NCRYPTSEC_PREFIX = "ncryptsec1"
    private const val PREFIX_END = '1'
    private const val NOSTR_URI_PREFIX = "nostr:"
    private const val NSEC_PAYLOAD_BYTES = 32
    private const val NIP49_STANDARD_LENGTH = 162
    private const val BECH32_FROM_BITS = 5
    private const val BECH32_TO_BITS = 8
    private const val ASCII_LIMIT = 128
    private const val HORIZONTAL_SPACES = " \t"
    private const val LINE_BREAKS = "\n\r"

    // Bech32 alphabet: a-z and 0-9 excluding b, i, o, 1.
    private val NSEC_TOKEN = Regex("(?i)nsec1[ac-hj-np-z02-9]{58}")

    // Mirrors IdentityEntryInput's NIP-49 body length bounds (standard v2 is 152 body chars).
    private val NCRYPTSEC_TOKEN = Regex("(?i)ncryptsec1[ac-hj-np-z02-9]{50,300}")

    /**
     * Returns the highest-risk secret kind present in [text], or null when no secret key is found.
     * Plaintext `nsec1...` takes priority over encrypted `ncryptsec1...`.
     */
    fun detect(text: String): OutgoingSecretKind? {
        if (!mayContainSecret(text)) return null
        return when {
            NSEC_TOKEN.overlappingMatches(text).any { resolveNsecRange(text, it) != null } ->
                OutgoingSecretKind.PrivateKey
            NCRYPTSEC_TOKEN.overlappingMatches(text).any { resolveNcryptsecRange(text, it) != null } ->
                OutgoingSecretKind.EncryptedPrivateKey
            else -> null
        }
    }

    /**
     * Removes every detected secret token (including any leading `nostr:` prefix) from [text],
     * collapsing whitespace only at the removal seams so unrelated lines and indentation stay intact.
     */
    fun stripSecrets(text: String): String {
        val ranges = secretRanges(text)
        if (ranges.isEmpty()) return text
        return spliceOutRanges(text, ranges)
    }

    /** Collects all merged, non-overlapping secret token ranges in [text] sorted by start offset. */
    fun secretRanges(text: String): List<IntRange> {
        if (!mayContainSecret(text)) return emptyList()
        val matches = mutableListOf<IntRange>()
        for (match in NSEC_TOKEN.overlappingMatches(text)) {
            resolveNsecRange(text, match)?.let(matches::add)
        }
        for (match in NCRYPTSEC_TOKEN.overlappingMatches(text)) {
            resolveNcryptsecRange(text, match)?.let(matches::add)
        }
        return mergeSecretRanges(matches)
    }

    /**
     * Fast-path precheck avoiding regex allocations on ordinary drafts. It runs on every keystroke, so it
     * looks only at the text before each `1`: comparing letters at every position took a large share of each
     * keystroke in a 75,000 character draft (#6461).
     */
    private fun mayContainSecret(text: String): Boolean =
        generateSequence(text.indexOf(PREFIX_END)) { text.indexOf(PREFIX_END, it + 1) }
            .takeWhile { it >= 0 }
            .any { text.hasPrefixEndingAt(it, NSEC_PREFIX) || text.hasPrefixEndingAt(it, NCRYPTSEC_PREFIX) }

    /** Resolves a bounded shape match or a glued checksum-valid 63-char `nsec1...` match. */
    private fun resolveNsecRange(
        text: String,
        match: MatchResult,
    ): IntRange? {
        val start = match.range.first
        val endExclusive = match.range.last + 1
        val bounded = isBoundary(text, start, endExclusive)
        val valid = bounded || isChecksumValidBech32(match.value, "nsec", NSEC_PAYLOAD_BYTES)
        return if (valid) withOptionalNostrPrefix(text, start) until endExclusive else null
    }

    /** Resolves a bounded shape match or a glued checksum-valid `ncryptsec1...` match. */
    private fun resolveNcryptsecRange(
        text: String,
        match: MatchResult,
    ): IntRange? {
        val start = match.range.first
        val endExclusive = match.range.last + 1
        val matchedEnd =
            when {
                isChecksumValidBech32(match.value, "ncryptsec", expectedBytes = null) -> endExclusive
                match.value.length > NIP49_STANDARD_LENGTH &&
                    isChecksumValidBech32(
                        match.value.substring(0, NIP49_STANDARD_LENGTH),
                        "ncryptsec",
                        expectedBytes = null,
                    ) -> start + NIP49_STANDARD_LENGTH
                isBoundary(text, start, endExclusive) -> endExclusive
                else -> null
            }
        return matchedEnd?.let { withOptionalNostrPrefix(text, start) until it }
    }

    /** Verifies Bech32 checksum, HRP, and optional decoded byte length for [candidate]. */
    private fun isChecksumValidBech32(
        candidate: String,
        expectedHrp: String,
        expectedBytes: Int?,
    ): Boolean {
        val decoded =
            NostrBech32Codec
                .decode(candidate.lowercase())
                ?.takeIf { it.hrp == expectedHrp }
                ?: return false
        val bytes =
            NostrBech32Codec.convertBits(
                values = decoded.data,
                fromBits = BECH32_FROM_BITS,
                toBits = BECH32_TO_BITS,
                pad = false,
            )
        return bytes != null && (expectedBytes == null || bytes.size == expectedBytes)
    }

    /** Removes [ranges] from [text] and collapses only adjacent horizontal spaces at removal seams. */
    private fun spliceOutRanges(
        text: String,
        ranges: List<IntRange>,
    ): String {
        val result = StringBuilder(text.length)
        var cursor = 0
        for (range in ranges) {
            if (range.first > cursor) result.append(text, cursor, range.first)
            val afterIndex = maxOf(cursor, range.last + 1)
            cursor = advancePastSeamWhitespace(result, text, afterIndex)
        }
        if (cursor < text.length) result.append(text, cursor, text.length)
        return if (result.isBlank()) "" else result.toString()
    }

    /** Collapses stray horizontal spaces at a single removal seam without altering other lines. */
    private fun advancePastSeamWhitespace(
        result: StringBuilder,
        text: String,
        afterIndex: Int,
    ): Int {
        val prevChar = result.lastOrNull() ?: '\n'
        val nextChar = text.getOrNull(afterIndex) ?: '\n'
        val prevIsSpace = prevChar in HORIZONTAL_SPACES
        val nextIsSpace = nextChar in HORIZONTAL_SPACES
        val dropFollowing = nextIsSpace && (prevChar in LINE_BREAKS || prevIsSpace)
        return when {
            dropFollowing -> {
                var next = afterIndex
                while (next < text.length && text[next] in HORIZONTAL_SPACES) next++
                next
            }
            nextChar in LINE_BREAKS && prevIsSpace -> {
                while (result.isNotEmpty() && result[result.length - 1] in HORIZONTAL_SPACES) {
                    result.deleteCharAt(result.length - 1)
                }
                afterIndex
            }
            else -> afterIndex
        }
    }

    /** Returns whether both edges of `[start, endExclusive)` sit at non-alphanumeric ASCII boundaries. */
    private fun isBoundary(
        text: String,
        start: Int,
        endExclusive: Int,
    ): Boolean {
        val leadingChar = text.getOrNull(start - 1)
        val trailingChar = text.getOrNull(endExclusive)
        val leadingAlphaNum = leadingChar != null && leadingChar.code < ASCII_LIMIT && leadingChar.isLetterOrDigit()
        val trailingAlphaNum = trailingChar != null && trailingChar.code < ASCII_LIMIT && trailingChar.isLetterOrDigit()
        return !leadingAlphaNum && !trailingAlphaNum
    }

    /** Extends [tokenStart] left to include a standalone `nostr:` URI prefix when present. */
    private fun withOptionalNostrPrefix(
        text: String,
        tokenStart: Int,
    ): Int {
        val prefixLength = NOSTR_URI_PREFIX.length
        val prefixStart = tokenStart - prefixLength
        val matchesPrefix =
            prefixStart >= 0 && text.regionMatches(prefixStart, NOSTR_URI_PREFIX, 0, prefixLength, ignoreCase = true)
        val beforePrefix = text.getOrNull(prefixStart - 1)
        val boundaryBefore = beforePrefix == null || beforePrefix.code >= ASCII_LIMIT || !beforePrefix.isLetterOrDigit()
        return if (matchesPrefix && boundaryBefore) prefixStart else tokenStart
    }
}

/** Whether [prefix], in any case, ends with the character at [end]. */
private fun String.hasPrefixEndingAt(
    end: Int,
    prefix: String,
): Boolean = regionMatches(end + 1 - prefix.length, prefix, 0, prefix.length, ignoreCase = true)

/** Yields a match for every candidate start so a rejected prefix cannot hide a later valid key. */
private fun Regex.overlappingMatches(text: String): Sequence<MatchResult> =
    generateSequence(find(text)) { previous ->
        val nextStart = previous.range.first + 1
        if (nextStart < text.length) find(text, nextStart) else null
    }

/** Merges overlapping secret ranges in ascending start order. */
private fun mergeSecretRanges(matches: List<IntRange>): List<IntRange> {
    if (matches.size <= 1) return matches
    val sorted = matches.sortedWith(compareBy<IntRange> { it.first }.thenBy { it.last })
    val merged = ArrayList<IntRange>(sorted.size)
    var current = sorted[0]
    for (index in 1 until sorted.size) {
        val next = sorted[index]
        if (next.first <= current.last) {
            if (next.last > current.last) current = current.first..next.last
        } else {
            merged += current
            current = next
        }
    }
    merged += current
    return merged
}
