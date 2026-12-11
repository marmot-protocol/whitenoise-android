package dev.ipf.whitenoise.android.audio.tts.speech

import java.util.Locale

/** Summarizes long opaque tokens (Nostr bech32, UUIDs, hex hashes, JWT/base64) for Default TTS mode. */
internal object TokenSpeechSummarizer {
    private const val NOSTR_SCHEME_LENGTH = 6
    private const val MIN_BECH32_LENGTH = 40
    private const val MIN_HEX_DIGITS = 16
    private const val MIN_BASE64_LENGTH = 24
    private const val MIN_JWT_PART_LENGTH = 8
    private const val MAX_BASE64_LOWER_RUN = 5
    private const val HEX_PREFIX_CHARS = 4
    private const val TAIL_CHARS = 4

    /** Regex fragment matching opaque tokens atomically inside prose or code scanners. */
    val candidatePattern: String =
        listOf(
            "(?:nostr:)?(?:npub|nprofile|note|nevent|naddr|nsec)1" +
                "[qpzry9x8gf2tvdw0s3jn54khce6mua7l]{34,}(?![\\p{L}\\p{N}])",
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}(?![\\p{L}\\p{N}])",
            "0[xX][0-9a-fA-F]{16,}(?![\\p{L}\\p{N}])",
            "[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}(?![\\p{L}\\p{N}])",
            "(?=[A-Za-z0-9+/_-]*[A-Z])(?=[A-Za-z0-9+/_-]*[a-z])(?=[A-Za-z0-9+/_-]*[0-9])" +
                "[A-Za-z0-9+/_-]{24,}={1,2}(?![\\p{L}\\p{N}])",
            "(?=[0-9a-fA-F]*[0-9])(?=[0-9a-fA-F]*[a-fA-F])[0-9a-fA-F]{16,}(?![\\p{L}\\p{N}])",
            "(?=[A-Za-z0-9_-]*[A-Z])(?=[A-Za-z0-9_-]*[a-z])(?=[A-Za-z0-9_-]*[0-9])" +
                "[A-Za-z0-9_-]{24,}(?![\\p{L}\\p{N}])",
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
            "^[A-Za-z0-9_-]{$MIN_JWT_PART_LENGTH,}\\." +
                "[A-Za-z0-9_-]{$MIN_JWT_PART_LENGTH,}\\." +
                "[A-Za-z0-9_-]{$MIN_JWT_PART_LENGTH,}$",
        )
    private val base64Pattern = Regex("^[A-Za-z0-9+/_-]{$MIN_BASE64_LENGTH,}={0,2}$")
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

    /** Summarizes JWTs and high-entropy base64/base64url tokens while sparing camelCase/snake_case identifiers. */
    private fun summarizeEncoded(token: String): String? =
        if (jwtPattern.matches(token) && token.length >= MIN_BASE64_LENGTH || hasBase64Shape(token)) {
            "encoded token"
        } else {
            null
        }

    /** Checks whether [token] looks like an opaque base64/base64url payload rather than a source identifier. */
    private fun hasBase64Shape(token: String): Boolean {
        val mixedCase = token.any(Char::isUpperCase) && token.any(Char::isLowerCase)
        if (!mixedCase || !token.any(Char::isDigit) || !base64Pattern.matches(token)) return false
        val hasPadding = token.endsWith('=')
        val excluded = ('_' in token && '-' !in token) || ('/' in token && '+' !in token)
        return hasPadding || (!excluded && !longLowercaseWord.containsMatchIn(token))
    }

    /** Speaks a short alphanumeric tail character by character so digits never fuse into large cardinals. */
    private fun spokenChars(value: String): String = EnglishNumbers.digits(value)
}
