package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.MarkdownInlineFfi

internal data class NostrBech32Decoded(
    val hrp: String,
    val data: List<Int>,
)

/** Minimal Bech32 codec shared by the temporary Android-side NIP-19 adapters. */
internal object NostrBech32Codec {
    fun decode(raw: String): NostrBech32Decoded? =
        raw
            .takeIf { it.isValidBech32Input() }
            ?.lowercase()
            ?.let(::splitAndDecode)

    fun convertBits(
        values: List<Int>,
        fromBits: Int,
        toBits: Int,
        pad: Boolean,
    ): List<Int>? {
        var accumulator = 0
        var bitCount = 0
        var valid = true
        val maxValue = (1 shl toBits) - 1
        val maxAccumulator = (1 shl (fromBits + toBits - 1)) - 1
        val result = mutableListOf<Int>()
        for (value in values) {
            if (value < 0 || (value ushr fromBits) != 0) {
                valid = false
                break
            }
            accumulator = ((accumulator shl fromBits) or value) and maxAccumulator
            bitCount += fromBits
            while (bitCount >= toBits) {
                bitCount -= toBits
                result += (accumulator ushr bitCount) and maxValue
            }
        }
        if (valid && pad && bitCount > 0) {
            result += (accumulator shl (toBits - bitCount)) and maxValue
        }
        val validRemainder =
            pad ||
                (bitCount < fromBits && ((accumulator shl (toBits - bitCount)) and maxValue) == 0)
        return result.takeIf { valid && validRemainder }
    }

    private fun String.isValidBech32Input(): Boolean {
        val validLength = isNotEmpty() && length <= MAX_NIP19_LENGTH
        val printable = all { it.code in MIN_PRINTABLE_ASCII..MAX_PRINTABLE_ASCII }
        val mixedCase = any { it in 'a'..'z' } && any { it in 'A'..'Z' }
        return validLength && printable && !mixedCase
    }

    private fun splitAndDecode(normalized: String): NostrBech32Decoded? {
        val separator = normalized.lastIndexOf(BECH32_SEPARATOR)
        val hasPayload = separator >= 1 && separator + 1 + BECH32_CHECKSUM_VALUES <= normalized.length
        val hrp = normalized.substring(0, separator.coerceAtLeast(0)).takeIf { hasPayload }
        val values =
            normalized
                .substring((separator + 1).coerceAtLeast(0))
                .map { BECH32_CHARSET.indexOf(it) }
                .takeIf { hasPayload && it.all { value -> value >= 0 } }
        return if (hrp != null && values != null && verifyChecksum(hrp, values)) {
            NostrBech32Decoded(hrp, values.dropLast(BECH32_CHECKSUM_VALUES))
        } else {
            null
        }
    }

    private fun verifyChecksum(
        hrp: String,
        values: List<Int>,
    ): Boolean = bech32Polymod(hrpExpand(hrp) + values) == 1

    private fun hrpExpand(hrp: String): List<Int> =
        hrp.map { it.code shr BECH32_RADIX_BITS } +
            listOf(0) +
            hrp.map { it.code and BECH32_LOW_BITS_MASK }

    private fun bech32Polymod(values: List<Int>): Int {
        var checksum = 1
        for (value in values) {
            val top = checksum ushr BECH32_POLYMOD_SHIFT
            checksum = ((checksum and BECH32_CHECKSUM_MASK) shl BECH32_RADIX_BITS) xor value
            for (index in BECH32_GENERATORS.indices) {
                if (((top ushr index) and 1) != 0) {
                    checksum = checksum xor BECH32_GENERATORS[index]
                }
            }
        }
        return checksum
    }

    private const val MAX_NIP19_LENGTH = 5_000
    private const val MIN_PRINTABLE_ASCII = 33
    private const val MAX_PRINTABLE_ASCII = 126
    private const val BECH32_CHECKSUM_VALUES = 6
    private const val BECH32_RADIX_BITS = 5
    private const val BECH32_LOW_BITS_MASK = 31
    private const val BECH32_POLYMOD_SHIFT = 25
    private const val BECH32_CHECKSUM_MASK = 0x1ffffff
    private const val BECH32_SEPARATOR = '1'
    private const val BECH32_CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    private val BECH32_GENERATORS =
        intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)
}

/**
 * [this] with every repeat of a represented event removed and the spacing around each one closed up, so the prose
 * reads as if the reference had never been typed: brackets or quotes left empty go, one space stays between words and
 * a line left empty loses its break. Without a repeat the list is returned as it is.
 */
internal fun List<MarkdownInlineFfi>.withoutRepeatsOf(represented: Set<String>): List<MarkdownInlineFfi> {
    if (none { it.repeatsRepresentedEvent(represented) }) return this
    val kept = ArrayList<MarkdownInlineFfi>(size)
    var afterRepeat = false
    var gap = false
    for (inline in this) {
        when {
            inline.repeatsRepresentedEvent(represented) -> {
                gap = kept.trimTrailingSpace() || gap
                afterRepeat = true
            }
            !afterRepeat -> kept += inline
            inline.isSpaceOnly() -> gap = true
            else -> {
                // Until something visible follows, closing up continues and carries any space still owed.
                val owed = kept.appendAfterRepeat(inline, gap)
                afterRepeat = owed != null
                gap = owed == true
            }
        }
    }
    if (afterRepeat) kept.dropTrailingBreaks()
    return kept
}

/** Trims the spaces that end the last kept text that is not empty, returning whether there were any. */
private fun MutableList<MarkdownInlineFfi>.trimTrailingSpace(): Boolean {
    val index = indexOfLast { it !is MarkdownInlineFfi.Text || it.content.isNotEmpty() }
    val previous = getOrNull(index) as? MarkdownInlineFfi.Text ?: return false
    val trimmed = previous.content.trimEnd(' ', '\t')
    this[index] = MarkdownInlineFfi.Text(trimmed)
    return trimmed.length != previous.content.length
}

/**
 * Appends the inline that follows a removed repeat. While that adds nothing visible, because a break would leave its
 * line empty or the removal emptied the text, nothing is appended and the result says whether a space is still owed.
 * Once something visible is appended the result is null.
 */
private fun MutableList<MarkdownInlineFfi>.appendAfterRepeat(
    inline: MarkdownInlineFfi,
    gap: Boolean,
): Boolean? =
    when {
        inline.isSoftOrHardBreak() ->
            if (isAtLineStart()) {
                false
            } else {
                add(inline)
                null
            }
        inline is MarkdownInlineFfi.Text -> {
            val text = closeUp(inline.content, gap)
            if (text.isBlank()) {
                text.isNotEmpty()
            } else {
                add(MarkdownInlineFfi.Text(text))
                null
            }
        }
        else -> {
            if (gap && !isAtLineStart()) add(MarkdownInlineFfi.Text(" "))
            add(inline)
            null
        }
    }

/**
 * [next] with the gap before it closed up. A bracket or quote pair left empty around the removed repeat goes with it,
 * a separator the text before already ends with is not repeated, and one space is kept when words continue on the
 * same line.
 */
private fun MutableList<MarkdownInlineFfi>.closeUp(
    next: String,
    gap: Boolean,
): String {
    var rest = next.trimStart(' ', '\t')
    var hadSpace = gap || rest.length != next.length
    val previousIndex = indexOfLast { it !is MarkdownInlineFfi.Text || it.content.isNotEmpty() }
    val previous = getOrNull(previousIndex) as? MarkdownInlineFfi.Text
    if (previous != null && closesEmptyPair(previous.content, rest)) {
        val trimmedBefore = previous.content.dropLast(1).trimEnd(' ', '\t')
        this[previousIndex] = MarkdownInlineFfi.Text(trimmedBefore)
        // A pair that was its own text leaves the space before it in the text before that.
        if (trimmedBefore.isEmpty()) trimTrailingSpace()
        rest = rest.drop(1).trimStart(' ', '\t')
        // The pair stood between what came before and after it, so words on either side stay apart.
        hadSpace = true
    }
    val lineStart = isAtLineStart()
    val textBefore = lastOrNull { it !is MarkdownInlineFfi.Text || it.content.isNotEmpty() } as? MarkdownInlineFfi.Text
    rest = rest.withoutRepeatedSeparator(lineStart, textBefore?.content)
    // An empty rest owes its space to whatever visible content follows.
    val continues = rest.firstOrNull()?.let { it !in CLOSING_PUNCTUATION } != false
    return if (hadSpace && continues && !lineStart) " $rest" else rest
}

/**
 * Whether [before] ends with an opening bracket or quote that [rest] closes at once, leaving an empty pair. A quote
 * that is its own closer opens a pair only at the start of a word, never as an apostrophe or a closing quote.
 */
private fun closesEmptyPair(
    before: String,
    rest: String,
): Boolean {
    val opener = before.lastOrNull()
    val closer = opener?.let(BRACKET_PAIRS::get)
    val opensHere = opener != closer || before.length == 1 || before[before.length - 2].isWhitespace()
    return closer != null && rest.firstOrNull() == closer && opensHere
}

/**
 * [this] without a leading separator that only followed the removed repeat: nothing is left for it to separate at the
 * start of a line, and the text before already ends with its own punctuation.
 */
private fun String.withoutRepeatedSeparator(
    lineStart: Boolean,
    textBefore: String?,
): String {
    val alreadyPunctuated = textBefore?.lastOrNull()?.let { it in ENDING_PUNCTUATION } == true
    return if ((lineStart || alreadyPunctuated) && firstOrNull()?.let { it in SEPARATORS } == true) {
        drop(1).trimStart(' ', '\t')
    } else {
        this
    }
}

/** Drops the line breaks and blank text a removed final repeat leaves at the end, so no blank last line remains. */
private fun MutableList<MarkdownInlineFfi>.dropTrailingBreaks() {
    while (lastOrNull()?.isBlankTail() == true) removeAt(lastIndex)
}

/** Whether [this] adds nothing visible at the end of a line: a line break or blank text. */
private fun MarkdownInlineFfi.isBlankTail(): Boolean {
    if (this is MarkdownInlineFfi.Text) return content.isBlank()
    return isSoftOrHardBreak()
}

/** Whether nothing but empty text has been kept since the start or the last line break. */
private fun List<MarkdownInlineFfi>.isAtLineStart(): Boolean {
    val previous = lastOrNull { it !is MarkdownInlineFfi.Text || it.content.isNotEmpty() }
    return previous == null || previous.isSoftOrHardBreak()
}

/** Whether [this] is text of spaces or tabs alone, which only separates a repeat from what follows. */
private fun MarkdownInlineFfi.isSpaceOnly(): Boolean {
    if (this !is MarkdownInlineFfi.Text) return false
    return content.isNotEmpty() && content.all { it == ' ' || it == '\t' }
}

// Openers whose closer may sit right after a removed repeat, so the empty pair goes with it.
private val BRACKET_PAIRS =
    mapOf('(' to ')', '[' to ']', '{' to '}', '«' to '»', '“' to '”', '‘' to '’', '"' to '"', '\'' to '\'')

// Punctuation that attaches to the word before it, so no space is kept ahead of it.
private const val CLOSING_PUNCTUATION = ".,;:!?)]}»”’…"

// Separators a removed reference can leave stranded at the start of a line or after the text's own punctuation.
private const val SEPARATORS = ".,;:"

// Punctuation that already ends the text before a removed reference.
private const val ENDING_PUNCTUATION = ".,;:!?"
