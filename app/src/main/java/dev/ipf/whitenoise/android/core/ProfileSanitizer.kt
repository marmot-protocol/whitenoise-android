package dev.ipf.whitenoise.android.core

import java.net.URI
import java.text.Normalizer

object ProfileSanitizer {
    private const val MAX_NAME_LENGTH = 80
    private const val MAX_ABOUT_LENGTH = 1000
    private const val MAX_MESSAGE_LENGTH = 8000

    /** Max consecutive Unicode mark code points after one base character (Zalgo guard). */
    private const val MAX_COMBINING_MARKS_PER_BASE = 4

    /**
     * Characters that render blank but are not whitespace or format characters:
     * Hangul fillers (including the halfwidth and compatibility forms) and the
     * blank braille pattern. Dropped from single-line names only; message text
     * keeps them because they are legitimate in Korean and braille content.
     */
    private val BLANK_NAME_CODE_UNITS = setOf(0x115F, 0x1160, 0x3164, 0xFFA0, 0x2800)
    private val blankLineRun = Regex("\n{3,}")
    private val whitespaceRun = Regex("\\s+")

    fun displayName(raw: String?): String? = singleLine(raw, MAX_NAME_LENGTH)

    fun about(raw: String?): String? = multiline(raw, MAX_ABOUT_LENGTH)

    fun messageBody(raw: String): String {
        val clamped = stripUnsafeDisplayText(raw).replace(blankLineRun, "\n\n").trim()
        return safeTake(clamped, MAX_MESSAGE_LENGTH)
    }

    /**
     * Normalize a URL received from protocol state without classifying it.
     * MDK is the sole owner of scheme, authority, host, port, redirect, DNS,
     * and size policy when [AvatarImageLoader] fetches these URLs. Android-only
     * private display handles are never protocol URLs and cannot cross this boundary.
     */
    fun protocolImageUrl(raw: String?): String? {
        val value = raw?.trim()?.takeIf(String::isNotEmpty)
        return value?.takeUnless(PrivateContactAvatarLoader::isPrivate)
    }

    /**
     * Validate an Android-owned, user-initiated HTTPS image URL before a
     * platform fetch or upload workflow. Protocol profile/group URLs must use
     * [protocolImageUrl] instead so their fetchability policy cannot drift from
     * MDK. [dev.ipf.whitenoise.android.media.sanitizeHttpsAvatarUrl] delegates
     * here for image search and paste-link flows.
     */
    @Suppress("ReturnCount") // Each URL trust-boundary violation fails closed before Android fetches it.
    fun androidOwnedHttpsImageUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        var candidate = raw.trim()
        // Upgrade a scheme-relative `//host/path` to https so a record that omits
        // the scheme still resolves to a safe absolute URL.
        if (candidate.startsWith("//")) candidate = "https:$candidate"
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() != "https") return null
        val host = uri.host
        if (host.isNullOrBlank()) return null
        // Reject embedded credentials (`https://user:pass@host`): they can leak
        // to the host and let `user@` mask the real authority.
        if (!uri.rawUserInfo.isNullOrEmpty()) return null
        if (uri.port != -1 && uri.port != 443) return null
        if (HostSafety.isPrivateOrLoopbackHost(host)) return null
        return candidate
    }

    /** [raw] as one safe display line of at most [maxLength] characters, or null when nothing visible is left. */
    private fun singleLine(
        raw: String?,
        maxLength: Int,
    ): String? {
        if (raw != null && raw.length <= maxLength && isPlainLine(raw)) return raw
        val collapsed =
            stripUnsafeDisplayText(normalizeCompatibilityForms(raw ?: ""))
                .filterNot { it.code in BLANK_NAME_CODE_UNITS }
                .split(whitespaceRun)
                .filter { it.isNotBlank() }
                .joinToString(" ")
        val displayText = normalizeExplicitTextEmoji(collapsed)
        return displayText.takeIf { it.isNotEmpty() }?.let { takeDisplayName(it, maxLength) }
    }

    private fun multiline(
        raw: String?,
        maxLength: Int,
    ): String? {
        val cleaned = stripUnsafeDisplayText(raw ?: "").trim()
        return cleaned.takeIf { it.isNotEmpty() }?.let { safeTake(it, maxLength) }
    }

    // `String.take(n)` counts UTF-16 code units, so a cap of 80 silently
    // becomes 40 for an emoji-heavy name and can also split a surrogate pair
    // at the boundary. Truncate by code points instead so MAX_NAME_LENGTH and
    // friends mean the same number of grapheme bases regardless of plane, and
    // back off if the cut would split a supported subdivision flag sequence.
    fun safeTake(
        value: String,
        maxLength: Int,
    ): String =
        when {
            maxLength <= 0 -> ""
            value.codePointCount(0, value.length) <= maxLength -> value
            else -> value.substring(0, subdivisionFlagSafeEnd(value, value.offsetByCodePoints(0, maxLength)))
        }

    /**
     * Adjusts a surrogate-safe UTF-16 prefix [end] so truncation never splits one of the
     * supported 7-codepoint subdivision flag sequences into a dangling black flag or partial
     * tag run.
     */
    internal fun subdivisionFlagSafeEnd(
        value: String,
        end: Int,
    ): Int {
        var safeEnd = end
        if (end in 1 until value.length) {
            var cursor = end
            var steps = 0
            while (steps < SUBDIVISION_FLAG_MAX_BACKTRACK && cursor > 0) {
                steps++
                cursor -= Character.charCount(Character.codePointBefore(value, cursor))
                val flag = matchSubdivisionFlagAt(value, cursor)
                if (flag != null && cursor + flag.length > end) {
                    safeEnd = cursor
                    break
                }
            }
        }
        return safeEnd
    }

    /** Strips unsafe invisible/control characters while preserving the three Unicode subdivision flags. */
    fun stripUnsafeDisplayText(value: String): String = stripUnsafe(value, preserveSubdivisionFlags = true)

    /** [value] without invisible, control, and text-direction characters; subdivision flags survive only when asked. */
    fun stripUnsafe(
        value: String,
        preserveSubdivisionFlags: Boolean = false,
    ): String {
        if (value.all(::isPlainTextCharacter)) return value
        return buildString(value.length) {
            var consecutiveCombiningMarks = 0
            var offset = 0
            while (offset < value.length) {
                if (preserveSubdivisionFlags) {
                    val flag = matchSubdivisionFlagAt(value, offset)
                    if (flag != null) {
                        consecutiveCombiningMarks = 0
                        append(flag)
                        offset += flag.length
                        continue
                    }
                }
                val cp = value.codePointAt(offset)
                offset += Character.charCount(cp)
                val type = Character.getType(cp)
                when {
                    cp == '\n'.code || cp == '\t'.code || cp == '\r'.code -> {
                        consecutiveCombiningMarks = 0
                        appendCodePoint(cp)
                    }
                    type == Character.CONTROL.toInt() -> Unit
                    type == Character.FORMAT.toInt() && cp != 0x200C && cp != 0x200D -> Unit
                    cp in 0xE0000..0xE007F -> Unit // supplementary TAG characters
                    cp in 0xE0100..0xE01EF -> Unit // supplementary variation selectors
                    cp == 0x200E || cp == 0x200F -> Unit
                    cp in 0x202A..0x202E -> Unit
                    cp in 0x2066..0x2069 -> Unit
                    cp == 0x061C -> Unit
                    cp == 0x200B || cp == 0xFEFF -> Unit
                    // More invisible/default-ignorable format chars abused for
                    // spoofing. ZWNJ (0x200C) and ZWJ (0x200D) are kept — they
                    // carry meaning in Indic/Arabic shaping and emoji sequences.
                    cp == 0x00AD -> Unit // soft hyphen
                    cp == 0x034F -> Unit // combining grapheme joiner
                    cp == 0x180E -> Unit // Mongolian vowel separator: default-ignorable since Unicode 6.3
                    cp == 0x2060 -> Unit // word joiner
                    cp in 0x2061..0x2064 -> Unit // invisible math operators
                    cp == 0x200C || cp == 0x200D -> appendCodePoint(cp)
                    isCombiningMark(type) -> {
                        if (consecutiveCombiningMarks < MAX_COMBINING_MARKS_PER_BASE) {
                            consecutiveCombiningMarks++
                            appendCodePoint(cp)
                        }
                    }
                    else -> {
                        consecutiveCombiningMarks = 0
                        appendCodePoint(cp)
                    }
                }
            }
        }
    }
}

/** ASCII that [ProfileSanitizer.stripUnsafe] always keeps: printable characters, tabs and line ends. */
private fun isPlainTextCharacter(char: Char): Boolean = char in ' '..'~' || char == '\n' || char == '\t' || char == '\r'

/**
 * Whether [value] is non-empty printable ASCII with single inner spaces only. Every step of the single-line cleaning
 * leaves such text unchanged, and most names are exactly that.
 */
private fun isPlainLine(value: String): Boolean {
    var previous = ' '
    for (char in value) {
        if (char !in ' '..'~' || (char == ' ' && previous == ' ')) return false
        previous = char
    }
    return previous != ' '
}

private const val BLACK_FLAG_CODE_POINT = 0x1F3F4
private const val TAG_ASCII_OFFSET = 0xE0000
private const val TAG_CANCEL_CODE_POINT = 0xE007F
private const val SUBDIVISION_FLAG_CODE_POINTS = 7
private const val SUBDIVISION_FLAG_LENGTH = SUBDIVISION_FLAG_CODE_POINTS * 2
private const val SUBDIVISION_FLAG_MAX_BACKTRACK = SUBDIVISION_FLAG_CODE_POINTS - 1

/**
 * The three Unicode fully-qualified emoji subdivision flags (England, Scotland, Wales).
 * Display text preserves only these exact 7-codepoint sequences; all other tag characters
 * remain stripped so arbitrary invisible tag runs cannot smuggle hidden text.
 */
private val SUBDIVISION_FLAGS =
    listOf(
        subdivisionFlag("gbeng"),
        subdivisionFlag("gbsct"),
        subdivisionFlag("gbwls"),
    )

// Fully qualified emoji from the picker whose characters have compatibility mappings.
private const val COMPATIBILITY_DEFAULT_EMOJI = "[🈁🈚🈯🈲🈳🈴🈵🈶🈸🈹🈺🉐🉑]"
private val compatibilityEmoji = Regex("[‼⁉™ℹⓂ㊗㊙🈂🈷]\uFE0F|$COMPATIBILITY_DEFAULT_EMOJI")
private val explicitTextEmoji = Regex("$COMPATIBILITY_DEFAULT_EMOJI\uFE0E")

/**
 * NFKC folds compatibility/fullwidth look-alikes to their canonical forms
 * (`ＡＢＣ` → `ABC`, `ﬁ` → `fi`), removing a large class of display-name
 * homoglyphs. Applied to the display-name surface only, not message
 * bodies, which must keep the author's exact text. This is compatibility
 * normalization, not full confusables mapping: it does not fold
 * cross-script look-alikes (Cyrillic `а` vs Latin `a`). Fully qualified
 * emoji keep their artwork. Impersonation matching uses its own normalization.
 */
private fun normalizeCompatibilityForms(value: String): String {
    val first = compatibilityEmoji.find(value) ?: return Normalizer.normalize(value, Normalizer.Form.NFKC)
    return buildString(value.length) {
        var offset = 0
        var match: MatchResult? = first
        while (match != null) {
            append(Normalizer.normalize(value.substring(offset, match.range.first), Normalizer.Form.NFKC))
            append(match.value)
            offset = match.range.last + 1
            match = match.next()
        }
        append(Normalizer.normalize(value.substring(offset), Normalizer.Form.NFKC))
    }
}

/** Folds explicit text forms after filtering can expose an adjacent text selector. */
private fun normalizeExplicitTextEmoji(value: String): String =
    if ('\uFE0E' in value) {
        explicitTextEmoji.replace(value) { Normalizer.normalize(it.value, Normalizer.Form.NFKC) }
    } else {
        value
    }

/** Keeps compatibility emoji whole and removes trailing space exposed by truncation. */
private fun takeDisplayName(
    value: String,
    maxLength: Int,
): String {
    val prefix = ProfileSanitizer.safeTake(value, maxLength)
    if (prefix.isNotEmpty() && value.getOrNull(prefix.length) == '\uFE0F') {
        val emojiStart = value.offsetByCodePoints(prefix.length, -1)
        if (compatibilityEmoji.matches(value.substring(emojiStart, prefix.length + 1))) {
            return prefix.substring(0, emojiStart).trimEnd()
        }
    }
    return prefix.trimEnd()
}

private fun matchSubdivisionFlagAt(
    value: String,
    offset: Int,
): String? =
    if (offset + SUBDIVISION_FLAG_LENGTH <= value.length && value.codePointAt(offset) == BLACK_FLAG_CODE_POINT) {
        SUBDIVISION_FLAGS.firstOrNull { flag -> value.regionMatches(offset, flag, 0, flag.length) }
    } else {
        null
    }

private fun subdivisionFlag(subdivision: String): String =
    buildString(SUBDIVISION_FLAG_LENGTH) {
        appendCodePoint(BLACK_FLAG_CODE_POINT)
        for (ch in subdivision) appendCodePoint(TAG_ASCII_OFFSET + ch.code)
        appendCodePoint(TAG_CANCEL_CODE_POINT)
    }

private fun isCombiningMark(type: Int): Boolean =
    type == Character.NON_SPACING_MARK.toInt() ||
        type == Character.COMBINING_SPACING_MARK.toInt() ||
        type == Character.ENCLOSING_MARK.toInt()
