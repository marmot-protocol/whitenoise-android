package dev.ipf.whitenoise.android.core

internal const val CANONICAL_NPUB_LENGTH = 63
private const val MENTION_CHIP_PREFIX = "@npub1"
private const val NPUB_PREFIX = "npub1"

/** True when [c] belongs to the lowercase Bech32 data alphabet (`[ac-hj-np-z02-9]`). */
internal fun isNpubBodyChar(c: Char): Boolean =
    (c in 'a'..'z' && c != 'b' && c != 'i' && c != 'o') ||
        (c in '0'..'9' && c != '1')

/** True when [value] has the exact length and case-insensitive Bech32 shape of a full `npub1…` string. */
internal fun matchesFullNpubShape(value: String): Boolean {
    if (value.length != CANONICAL_NPUB_LENGTH) return false
    if (!value.regionMatches(0, NPUB_PREFIX, 0, NPUB_PREFIX.length, ignoreCase = true)) return false
    for (i in NPUB_PREFIX.length until CANONICAL_NPUB_LENGTH) {
        val c = value[i]
        val folded = if (c in 'A'..'Z') c.lowercaseChar() else c
        if (!isNpubBodyChar(folded)) return false
    }
    return true
}

/**
 * Exclusive end index of the greedy `@npub1…` chip starting at [atIndex], or `-1` when [atIndex] does
 * not begin a valid chip (requires at least one Bech32 body character after `@npub1`).
 */
internal fun mentionChipEndAt(
    text: String,
    atIndex: Int,
): Int {
    val prefixEnd = atIndex + MENTION_CHIP_PREFIX.length
    if (atIndex < 0 || prefixEnd >= text.length) return -1
    if (!text.regionMatches(atIndex, MENTION_CHIP_PREFIX, 0, MENTION_CHIP_PREFIX.length)) return -1
    if (!isNpubBodyChar(text[prefixEnd])) return -1
    var end = prefixEnd + 1
    while (end < text.length && isNpubBodyChar(text[end])) end++
    return end
}

/**
 * Start index of the first word-boundary mention chip (`@npub1…`) in [text], or `-1` when none exists.
 * Avoids regex overhead and list allocation on the common path where no mention is present.
 */
internal fun firstMentionChipStart(text: String): Int {
    var idx = text.indexOf(MENTION_CHIP_PREFIX)
    while (idx >= 0) {
        if ((idx == 0 || text[idx - 1].isWhitespace()) && mentionChipEndAt(text, idx) > 0) {
            return idx
        }
        idx = text.indexOf(MENTION_CHIP_PREFIX, idx + 1)
    }
    return -1
}

/**
 * Ranges of every mention chip (`@npub1…` at a word boundary) in [text], scanned linearly without regex
 * or intermediate sequence allocations.
 */
internal fun mentionChipRanges(text: String): List<IntRange> {
    var idx = text.indexOf(MENTION_CHIP_PREFIX)
    if (idx < 0) return emptyList()
    var result: MutableList<IntRange>? = null
    while (idx >= 0) {
        if (idx == 0 || text[idx - 1].isWhitespace()) {
            val end = mentionChipEndAt(text, idx)
            if (end > 0) {
                if (result == null) result = ArrayList()
                result.add(idx until end)
                idx = text.indexOf(MENTION_CHIP_PREFIX, end)
                continue
            }
        }
        idx = text.indexOf(MENTION_CHIP_PREFIX, idx + 1)
    }
    return result ?: emptyList()
}

/**
 * If a word-boundary mention chip ends exactly at exclusive index [end] in [text], return its inclusive
 * range; else null. Scans backward in O(chip length) because `'1'` is excluded from the Bech32 body alphabet.
 */
internal fun mentionChipEndingAt(
    text: String,
    end: Int,
): IntRange? {
    if (end <= MENTION_CHIP_PREFIX.length || end > text.length) return null
    // Greedy chip match: if another body character follows [end], the chip extends past [end].
    if (end < text.length && isNpubBodyChar(text[end])) return null
    var i = end - 1
    if (!isNpubBodyChar(text[i])) return null
    while (i > 0 && isNpubBodyChar(text[i - 1])) i--
    val start = i - MENTION_CHIP_PREFIX.length
    if (start < 0) return null
    if (start > 0 && !text[start - 1].isWhitespace()) return null
    if (!text.regionMatches(start, MENTION_CHIP_PREFIX, 0, MENTION_CHIP_PREFIX.length)) return null
    return start until end
}
