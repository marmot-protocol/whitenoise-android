package dev.ipf.whitenoise.android.core

import java.net.IDN
import java.text.Normalizer
import java.util.Locale

private val singleNamePattern = Regex("[\\p{L}\\p{M}]+")

/** Confusable-resistant skeleton and spoofing signals extracted from a single label. */
internal data class NormalizedLabel(
    val skeleton: String,
    val rawFolded: String,
    val rawVisibleLower: String,
    val hadHiddenSpoofingChars: Boolean,
    val hadCompatibilityHomoglyphs: Boolean,
    val hadScriptHomoglyphs: Boolean,
    val singleName: Boolean,
)

/**
 * Normalizes names and NIP-05 domains into confusable-resistant skeletons and checks
 * O(n) Damerau-Levenshtein distance <= 1 without heap allocations.
 */
internal object ImpersonationSkeleton {
    private val alwaysSpoofingCodePoints =
        setOf(
            0x115F,
            0x1160,
            0x3164,
            0xFFA0,
            0x2800,
            SOFT_HYPHEN,
            COMBINING_GRAPHEME_JOINER,
            MONGOLIAN_VOWEL_SEPARATOR,
        )
    private val separatorCodePoints = setOf('_'.code, '-'.code, '.'.code)

    /**
     * Scripts whose orthography legitimately uses ZWNJ (`U+200C`) or ZWJ (`U+200D`) for
     * shaping or conjunct ligatures, aligned with [ProfileSanitizer.stripUnsafe].
     */
    private val joinerScripts =
        setOf(
            Character.UnicodeScript.ARABIC,
            Character.UnicodeScript.SYRIAC,
            Character.UnicodeScript.THAANA,
            Character.UnicodeScript.NKO,
            Character.UnicodeScript.MANDAIC,
            Character.UnicodeScript.DEVANAGARI,
            Character.UnicodeScript.BENGALI,
            Character.UnicodeScript.GURMUKHI,
            Character.UnicodeScript.GUJARATI,
            Character.UnicodeScript.ORIYA,
            Character.UnicodeScript.TAMIL,
            Character.UnicodeScript.TELUGU,
            Character.UnicodeScript.KANNADA,
            Character.UnicodeScript.MALAYALAM,
            Character.UnicodeScript.SINHALA,
            Character.UnicodeScript.MYANMAR,
            Character.UnicodeScript.KHMER,
            Character.UnicodeScript.TIBETAN,
            Character.UnicodeScript.JAVANESE,
            Character.UnicodeScript.BALINESE,
            Character.UnicodeScript.SUNDANESE,
        )

    /**
     * Curated subset of cross-script single-character visual confusables derived from
     * Unicode Technical Standard #39 (`confusables.txt`, Unicode License v3,
     * https://www.unicode.org/Public/security/latest/confusables.txt).
     *
     * Applied before lowercasing so uppercase-only visual homoglyphs (such as Cyrillic `В` -> `b`
     * and Greek `Η` -> `h`, `Ν` -> `n`) fold accurately without conflating distinct lowercase glyphs.
     */
    private val confusableMap: Map<Char, Char> =
        mapOf(
            // Cyrillic uppercase
            '\u0410' to 'a', // А
            '\u0412' to 'b', // В
            '\u0421' to 'c', // С
            '\u0415' to 'e', // Е
            '\u041D' to 'h', // Н
            '\u0406' to 'i', // І
            '\u0407' to 'i', // Ї
            '\u0408' to 'j', // Ј
            '\u041A' to 'k', // К
            '\u041C' to 'm', // М
            '\u041E' to 'o', // О
            '\u0420' to 'p', // Р
            '\u0405' to 's', // Ѕ
            '\u0422' to 't', // Т
            '\u0425' to 'x', // Х
            '\u0423' to 'y', // У
            '\u04AE' to 'y', // Ү
            '\u04C0' to 'l', // Ӏ
            // Cyrillic lowercase
            '\u0430' to 'a', // а
            '\u0432' to 'b', // в
            '\u0441' to 'c', // с
            '\u0435' to 'e', // е
            '\u043D' to 'h', // н
            '\u0456' to 'i', // і
            '\u0457' to 'i', // ї
            '\u0458' to 'j', // ј
            '\u043A' to 'k', // к
            '\u043C' to 'm', // м
            '\u043E' to 'o', // о
            '\u0440' to 'p', // р
            '\u0455' to 's', // ѕ
            '\u0442' to 't', // т
            '\u0445' to 'x', // х
            '\u0443' to 'y', // у
            '\u04AF' to 'y', // ү
            '\u04CF' to 'l', // ӏ
            '\u0501' to 'd', // ԁ
            '\u051B' to 'q', // ԛ
            '\u051D' to 'w', // ԝ
            '\u04BB' to 'h', // һ
            '\u0475' to 'v', // ѵ
            // Greek uppercase
            '\u0391' to 'a', // Α
            '\u0392' to 'b', // Β
            '\u0395' to 'e', // Ε
            '\u0396' to 'z', // Ζ
            '\u0397' to 'h', // Η
            '\u0399' to 'i', // Ι
            '\u039A' to 'k', // Κ
            '\u039C' to 'm', // Μ
            '\u039D' to 'n', // Ν
            '\u039F' to 'o', // Ο
            '\u03A1' to 'p', // Ρ
            '\u03A4' to 't', // Τ
            '\u03A5' to 'y', // Υ
            '\u03A7' to 'x', // Χ
            // Greek lowercase
            '\u03B1' to 'a', // α
            '\u03B2' to 'b', // β
            '\u03B5' to 'e', // ε
            '\u03B7' to 'n', // η
            '\u03B9' to 'i', // ι
            '\u03BA' to 'k', // κ
            '\u03BD' to 'v', // ν
            '\u03BF' to 'o', // ο
            '\u03C1' to 'p', // ρ
            '\u03C2' to 's', // ς
            '\u03C4' to 't', // τ
            '\u03C5' to 'u', // υ
            '\u03C7' to 'x', // χ
            // Armenian & Latin confusables
            '\u0570' to 'h', // հ
            '\u0578' to 'n', // ո
            '\u0585' to 'o', // օ
            '\u057D' to 'u', // ս
            '\u0561' to 'w', // ա
            '\u0581' to 'g', // ց
            '\u0131' to 'i', // ı (dotless i)
            '\u0237' to 'j', // ȷ (dotless j)
            '\u017F' to 's', // ſ (long s)
            '\u0261' to 'g', // ɡ (script g)
            '\u0269' to 'i', // ɩ
            '\u026A' to 'i', // ɪ
            '\u2113' to 'l', // ℓ
        )

    /** Produces a confusable-resistant skeleton for a display name, nickname, or handle. */
    fun normalizeLabel(raw: String): NormalizedLabel {
        val rawVisibleLower = collapseSeparatorsLower(raw)
        val (stripped, hadHidden) = stripFormatAndControl(raw)
        val nfkc = Normalizer.normalize(stripped, Normalizer.Form.NFKC)
        val hadCompat = nfkc != stripped && containsCompatibilityHomoglyph(stripped)
        val nfd = Normalizer.normalize(nfkc, Normalizer.Form.NFD)
        val rawFolded = StringBuilder(nfd.length)
        val skeleton = StringBuilder(nfd.length)
        var hadScript = false

        var index = 0
        while (index < nfd.length) {
            val cp = nfd.codePointAt(index)
            index += Character.charCount(cp)
            if (isIgnorableOrSeparator(cp)) continue
            if (cp <= Char.MAX_VALUE.code) {
                val ch = cp.toChar()
                rawFolded.append(ch.lowercaseChar())
                val mapped = confusableMap[ch]
                if (mapped != null) {
                    hadScript = true
                    skeleton.append(mapped)
                } else {
                    skeleton.append(ch.lowercaseChar())
                }
            } else {
                val lower = String(Character.toChars(cp)).lowercase(Locale.ROOT)
                rawFolded.append(lower)
                skeleton.append(lower)
            }
        }
        return NormalizedLabel(
            skeleton = skeleton.toString(),
            rawFolded = rawFolded.toString(),
            rawVisibleLower = rawVisibleLower,
            hadHiddenSpoofingChars = hadHidden,
            hadCompatibilityHomoglyphs = hadCompat,
            hadScriptHomoglyphs = hadScript,
            singleName = singleNamePattern.matches(raw),
        )
    }

    /** Parses a full `local@domain` NIP-05 identifier into lowercased `(local, domain)`, or null if invalid. */
    fun parseNip05(raw: String?): Pair<String, String>? {
        val trimmed = raw?.trim()?.takeIf { '@' in it } ?: return null
        val local = trimmed.substringBeforeLast('@').trim().lowercase(Locale.ROOT)
        val domain = extractNip05Domain(trimmed.substringAfterLast('@'))
        val valid = local.isNotEmpty() && local.none(Char::isWhitespace) && domain != null
        return if (valid) local to requireNotNull(domain) else null
    }

    /** Extracts a canonical lowercased domain from a NIP-05 identifier (`user@domain`) or bare domain. */
    fun extractNip05Domain(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val domainPart = if ('@' in trimmed) trimmed.substringAfterLast('@') else trimmed
        val canonical = domainPart.trim().trimEnd('.').lowercase(Locale.ROOT)
        val valid = canonical.isNotEmpty() && '.' in canonical && canonical.none(Char::isWhitespace)
        return canonical.takeIf { valid }
    }

    /** Decodes Punycode labels and normalizes each DNS label into a dot-joined skeleton. */
    fun normalizeDomainSkeleton(domain: String): String {
        val decoded =
            runCatching { IDN.toUnicode(domain, IDN.ALLOW_UNASSIGNED) }
                .getOrDefault(domain)
        return decoded
            .split('.')
            .joinToString(".") { label -> normalizeLabel(label).skeleton }
    }

    /** Returns true iff the optimal-string-alignment (Damerau-Levenshtein) distance between [a] and [b] is <= 1. */
    fun isWithinEditDistanceOne(
        a: String,
        b: String,
    ): Boolean {
        val lengthDiff = a.length - b.length
        return when {
            a == b -> true
            lengthDiff < -1 || lengthDiff > 1 -> false
            else -> checkSingleEdit(a, b, lengthDiff)
        }
    }

    /** Checks single substitution, adjacent transposition, insertion, or deletion after the shared prefix. */
    private fun checkSingleEdit(
        a: String,
        b: String,
        lengthDiff: Int,
    ): Boolean {
        val minLen = minOf(a.length, b.length)
        var i = 0
        while (i < minLen && a[i] == b[i]) i++
        return when (lengthDiff) {
            0 -> {
                val substitution = a.regionMatches(i + 1, b, i + 1, a.length - i - 1)
                val swapped = i + 1 < a.length && a[i] == b[i + 1] && a[i + 1] == b[i]
                val transposition = swapped && a.regionMatches(i + 2, b, i + 2, a.length - i - 2)
                substitution || transposition
            }
            1 -> a.regionMatches(i + 1, b, i, b.length - i)
            else -> a.regionMatches(i, b, i + 1, a.length - i)
        }
    }

    /** Lowercases [raw] and removes separator characters while preserving original script, joiners, and BiDi chars. */
    private fun collapseSeparatorsLower(raw: String): String {
        val lower = raw.lowercase(Locale.ROOT)
        val out = StringBuilder(lower.length)
        var index = 0
        while (index < lower.length) {
            val cp = lower.codePointAt(index)
            index += Character.charCount(cp)
            if (!Character.isWhitespace(cp) && cp !in separatorCodePoints) {
                out.appendCodePoint(cp)
            }
        }
        return out.toString()
    }

    /**
     * Strips format, control, and blank-filler characters from [raw], flagging [Pair.second] when
     * always-spoofing characters or out-of-context ZWNJ/ZWJ joiners appear.
     */
    private fun stripFormatAndControl(raw: String): Pair<String, Boolean> {
        var hadHidden = false
        val out = StringBuilder(raw.length)
        var index = 0
        while (index < raw.length) {
            val cp = raw.codePointAt(index)
            val nextIndex = index + Character.charCount(cp)
            val prevCp = if (index > 0) raw.codePointBefore(index) else null
            val nextCp = if (nextIndex < raw.length) raw.codePointAt(nextIndex) else null
            index = nextIndex
            val type = Character.getType(cp)
            when {
                cp == ZWNJ || cp == ZWJ -> {
                    val legitimateJoiner = isJoinerScriptOrEmoji(prevCp) || isJoinerScriptOrEmoji(nextCp)
                    if (!legitimateJoiner) hadHidden = true
                }
                type == Character.FORMAT.toInt() || type == Character.CONTROL.toInt() -> hadHidden = true
                cp in alwaysSpoofingCodePoints || cp in TAG_BLOCK_START..TAG_BLOCK_END -> hadHidden = true
                else -> out.appendCodePoint(cp)
            }
        }
        return out.toString() to hadHidden
    }

    /** True when [cp] belongs to an emoji sequence or a script that legitimately uses ZWNJ/ZWJ. */
    private fun isJoinerScriptOrEmoji(cp: Int?): Boolean {
        if (cp == null) return false
        val isEmoji = cp == VARIATION_SELECTOR_16 || Character.getType(cp) == Character.OTHER_SYMBOL.toInt()
        return isEmoji || Character.UnicodeScript.of(cp) in joinerScripts
    }

    /** True when [value] contains fullwidth letters/digits, mathematical alphanumerics, or letterlike homoglyphs. */
    private fun containsCompatibilityHomoglyph(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val cp = value.codePointAt(index)
            index += Character.charCount(cp)
            val isFullwidthAlnum =
                cp in FULLWIDTH_DIGIT_START..FULLWIDTH_DIGIT_END ||
                    cp in FULLWIDTH_UPPER_START..FULLWIDTH_UPPER_END ||
                    cp in FULLWIDTH_LOWER_START..FULLWIDTH_LOWER_END
            val isMathOrEnclosed =
                cp in MATH_ALPHA_START..MATH_ALPHA_END ||
                    cp in ENCLOSED_ALPHA_START..ENCLOSED_ALPHA_END ||
                    cp in LETTERLIKE_START..LETTERLIKE_END
            if (isFullwidthAlnum || isMathOrEnclosed) return true
        }
        return false
    }

    /**
     * Strips optional combining diacritical marks (Latin/Greek/Cyrillic diacritics, Arabic harakat,
     * and Hebrew niqqud) plus separators while preserving script-essential Thai and Indic vowel/tone marks.
     */
    private fun isIgnorableOrSeparator(cp: Int): Boolean {
        val isCombiningDiacritic =
            cp in COMBINING_DIACRITIC_START..COMBINING_DIACRITIC_END ||
                cp in COMBINING_DIACRITIC_EXT_START..COMBINING_DIACRITIC_EXT_END ||
                cp in COMBINING_DIACRITIC_SUPP_START..COMBINING_DIACRITIC_SUPP_END
        val isOptionalMark =
            cp in COMBINING_SYMBOL_MARK_START..COMBINING_SYMBOL_MARK_END ||
                cp in COMBINING_HALF_MARK_START..COMBINING_HALF_MARK_END ||
                cp in ARABIC_HARAKAT_START..ARABIC_HARAKAT_END ||
                cp in ADDITIONAL_ARABIC_VOWEL_START..ADDITIONAL_ARABIC_VOWEL_END
        val isHebrewOrSeparator =
            cp in HEBREW_NIQQUD_START..HEBREW_NIQQUD_END ||
                Character.isWhitespace(cp) ||
                cp in separatorCodePoints
        return isCombiningDiacritic || isOptionalMark || isHebrewOrSeparator
    }

    private const val ZWNJ = 0x200C
    private const val ZWJ = 0x200D
    private const val VARIATION_SELECTOR_16 = 0xFE0F
    private const val SOFT_HYPHEN = 0x00AD
    private const val COMBINING_GRAPHEME_JOINER = 0x034F
    private const val MONGOLIAN_VOWEL_SEPARATOR = 0x180E
    private const val TAG_BLOCK_START = 0xE0000
    private const val TAG_BLOCK_END = 0xE007F
    private const val FULLWIDTH_DIGIT_START = 0xFF10
    private const val FULLWIDTH_DIGIT_END = 0xFF19
    private const val FULLWIDTH_UPPER_START = 0xFF21
    private const val FULLWIDTH_UPPER_END = 0xFF3A
    private const val FULLWIDTH_LOWER_START = 0xFF41
    private const val FULLWIDTH_LOWER_END = 0xFF5A
    private const val MATH_ALPHA_START = 0x1D400
    private const val MATH_ALPHA_END = 0x1D7FF
    private const val ENCLOSED_ALPHA_START = 0x24B6
    private const val ENCLOSED_ALPHA_END = 0x24EA
    private const val LETTERLIKE_START = 0x2100
    private const val LETTERLIKE_END = 0x214F
    private const val COMBINING_DIACRITIC_START = 0x0300
    private const val COMBINING_DIACRITIC_END = 0x036F
    private const val COMBINING_DIACRITIC_EXT_START = 0x1AB0
    private const val COMBINING_DIACRITIC_EXT_END = 0x1AFF
    private const val COMBINING_DIACRITIC_SUPP_START = 0x1DC0
    private const val COMBINING_DIACRITIC_SUPP_END = 0x1DFF
    private const val COMBINING_SYMBOL_MARK_START = 0x20D0
    private const val COMBINING_SYMBOL_MARK_END = 0x20FF
    private const val COMBINING_HALF_MARK_START = 0xFE20
    private const val COMBINING_HALF_MARK_END = 0xFE2F
    private const val ARABIC_HARAKAT_START = 0x064B
    private const val ARABIC_HARAKAT_END = 0x0652

    // Fold optional vowel signs but retain madda and hamza (U+0653–55, U+065F), including NFD forms.
    private const val ADDITIONAL_ARABIC_VOWEL_START = 0x0656
    private const val ADDITIONAL_ARABIC_VOWEL_END = 0x065E
    private const val HEBREW_NIQQUD_START = 0x0591
    private const val HEBREW_NIQQUD_END = 0x05C7
}
