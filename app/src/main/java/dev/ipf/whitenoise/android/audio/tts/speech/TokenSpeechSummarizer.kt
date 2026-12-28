package dev.ipf.whitenoise.android.audio.tts.speech

import java.util.Locale

/** Summarizes long opaque tokens (Nostr bech32, UUIDs, hex hashes, JWT/base64) for Default TTS mode. */
internal object TokenSpeechSummarizer {
    private const val NOSTR_SCHEME_LENGTH = 6
    private const val MIN_BECH32_LENGTH = 40
    private const val MIN_HEX_DIGITS = 16
    private const val MIN_BASE64_LENGTH = 24
    private const val BASE64_QUANTUM = 4
    private const val MIN_JWT_PART_LENGTH = 8
    private const val MAX_BASE64_LOWER_RUN = 5
    private const val HEX_PREFIX_CHARS = 4
    private const val TAIL_CHARS = 4

    private const val IDENTIFIER_LEAD = "(?:[a-z]{2,}+(?:[0-9]++[a-z]*+)*+|[a-z](?=[A-Z]))?"
    private const val IDENTIFIER_WORD = "(?:[A-Z][a-z]{2,}+|[AEIOUY][a-z]|[A-Z][aeiouy])(?:[0-9]++[a-z]*+)*+"
    private const val IDENTIFIER_ACRONYM = "[A-Z]++[0-9]++|[A-Z]{2,}s?(?=[A-Z][a-z]|(?![A-Za-z0-9]))"
    private const val CAMEL_IDENTIFIER_BODY = "$IDENTIFIER_LEAD(?:$IDENTIFIER_WORD|$IDENTIFIER_ACRONYM)++"

    /**
     * Regex fragment matching opaque tokens atomically inside prose or code scanners. A padded base64 token is a whole
     * `[A-Za-z0-9+/]` run, so that alternative never starts inside one: tried from every offset, it rescanned the rest
     * of the run each time, and a 32,000-character run took seconds (#6384).
     */
    val candidatePattern: String =
        listOf(
            "(?i:(?:(?<![\\p{L}\\p{N}_])nostr:)?(?:npub|nprofile|note|nevent|naddr|nsec)1" +
                "[qpzry9x8gf2tvdw0s3jn54khce6mua7l]{35,})(?![\\p{L}\\p{N}])",
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}(?![\\p{L}\\p{N}])",
            "0[xX][0-9a-fA-F]{16,}(?![\\p{L}\\p{N}])",
            "eyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}(?![\\p{L}\\p{N}])",
            "(?<![A-Za-z0-9+/])(?=[A-Za-z0-9+/]*[A-Z])(?=[A-Za-z0-9+/]*[a-z])(?=[A-Za-z0-9+/]*[0-9+/])" +
                "(?![A-Za-z0-9+/]*[a-z]{6,})(?!$CAMEL_IDENTIFIER_BODY=)" +
                "(?:[A-Za-z0-9+/]{4}){5,}(?:[A-Za-z0-9+/]{3}=|[A-Za-z0-9+/]{2}==)(?![\\p{L}\\p{N}=])",
            "(?=[0-9a-fA-F]*[0-9])(?=[0-9a-fA-F]*[a-fA-F])[0-9a-fA-F]{16,}(?![\\p{L}\\p{N}])",
            "(?=[A-Za-z0-9]*[A-Z])(?=[A-Za-z0-9]*[a-z])(?=[A-Za-z0-9]*[0-9])" +
                "(?![A-Za-z0-9]*[a-z]{6,})(?!$CAMEL_IDENTIFIER_BODY(?![\\p{L}\\p{N}]))" +
                "[A-Za-z0-9]{24,}(?![\\p{L}\\p{N}])",
        ).joinToString("|")

    private val nostrBech32Pattern =
        Regex(
            "^(?:nostr:)?(npub|nprofile|note|nevent|naddr|nsec)1[qpzry9x8gf2tvdw0s3jn54khce6mua7l]+$",
            RegexOption.IGNORE_CASE,
        )
    private val uuidPattern =
        Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    private val prefixedHexPattern = Regex("^0[xX]([0-9a-fA-F]{$MIN_HEX_DIGITS,})$")
    private val bareHexPattern = Regex("^[0-9a-fA-F]{$MIN_HEX_DIGITS,}$")
    private val jwtPattern =
        Regex(
            "^eyJ[A-Za-z0-9_-]{5,}\\." +
                "[A-Za-z0-9_-]{$MIN_JWT_PART_LENGTH,}\\." +
                "[A-Za-z0-9_-]{$MIN_JWT_PART_LENGTH,}$",
        )
    private val paddedBase64Pattern = Regex("^[A-Za-z0-9+/]{22,}={1,2}$")
    private val unpaddedBase64Pattern = Regex("^[A-Za-z0-9]{$MIN_BASE64_LENGTH,}$")
    private val camelCaseIdentifierPattern = Regex("^$CAMEL_IDENTIFIER_BODY$")
    private val longLowercaseWord = Regex("[a-z]{${MAX_BASE64_LOWER_RUN + 1},}")

    /** Returns a concise spoken summary for an opaque [token] in Default mode, or null if not opaque. */
    fun summarize(
        token: String,
        context: SpeechContext,
    ): String? {
        if (context.mode == SpeechMode.LiteralCode) return null
        return summarizeNostr(token)
            ?: summarizeUuid(token)
            ?: summarizeHex(token)
            ?: summarizeEncoded(token)
    }

    /** Summarizes a Nostr bech32 entity of at least [MIN_BECH32_LENGTH] characters. */
    private fun summarizeNostr(token: String): String? {
        val bare = if (token.startsWith("nostr:", ignoreCase = true)) token.drop(NOSTR_SCHEME_LENGTH) else token
        val match = if (bare.length >= MIN_BECH32_LENGTH) nostrBech32Pattern.matchEntire(token) else null
        return match?.let { found ->
            val label =
                when (found.groupValues[1].lowercase(Locale.ROOT)) {
                    "npub", "nsec" -> "Nostr key"
                    "nprofile" -> "Nostr profile"
                    "note", "nevent" -> "Nostr event"
                    "naddr" -> "Nostr address"
                    else -> "Nostr token"
                }
            "$label ending in ${spokenChars(bare.takeLast(TAIL_CHARS))}"
        }
    }

    /** Summarizes a canonical 8-4-4-4-12 UUID by its trailing characters. */
    private fun summarizeUuid(token: String): String? =
        if (uuidPattern.matches(token)) {
            "U U I D ending in ${spokenChars(token.takeLast(TAIL_CHARS))}"
        } else {
            null
        }

    /** Summarizes a long hex literal or mixed hex digest without matching all-digit numbers or plain words. */
    private fun summarizeHex(token: String): String? {
        val prefixed = prefixedHexPattern.matchEntire(token)?.groupValues?.get(1)
        val body =
            when {
                prefixed != null -> prefixed
                bareHexPattern.matches(token) && token.any(Char::isDigit) && token.any(Char::isLetter) -> token
                else -> null
            }
        return body?.let {
            "hex ${spokenChars(it.take(HEX_PREFIX_CHARS))} to ${spokenChars(it.takeLast(TAIL_CHARS))}"
        }
    }

    /** Summarizes compact JWTs and high-entropy base64 tokens while sparing camelCase/dotted identifiers. */
    private fun summarizeEncoded(token: String): String? =
        if (jwtPattern.matches(token) || hasBase64Shape(token)) {
            "encoded token"
        } else {
            null
        }

    /** Checks whether [token] has genuine base64 entropy rather than camelCase or identifier structure. */
    private fun hasBase64Shape(token: String): Boolean {
        val isPadded = token.endsWith('=')
        val matchesCharset =
            if (isPadded) {
                token.length >= MIN_BASE64_LENGTH &&
                    token.length % BASE64_QUANTUM == 0 &&
                    paddedBase64Pattern.matches(token)
            } else {
                unpaddedBase64Pattern.matches(token)
            }
        if (!matchesCharset || longLowercaseWord.containsMatchIn(token)) return false
        val body = token.trimEnd('=')
        val hasMixedCase = body.any(Char::isUpperCase) && body.any(Char::isLowerCase)
        val hasEntropyChar = body.any(Char::isDigit) || '+' in body || '/' in body
        return hasMixedCase && hasEntropyChar && !camelCaseIdentifierPattern.matches(body)
    }

    /** Speaks a short alphanumeric tail character by character so digits never fuse into large cardinals. */
    private fun spokenChars(value: String): String = EnglishNumbers.digits(value)
}
