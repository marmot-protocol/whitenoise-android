package dev.ipf.whitenoise.android.core

internal const val CANONICAL_NPUB_LENGTH = 63
private const val MENTION_CHIP_PREFIX = "@npub1"

/** True when [c] belongs to the lowercase Bech32 data alphabet (`[ac-hj-np-z02-9]`). */
internal fun isNpubBodyChar(c: Char): Boolean =
    (c in 'a'..'z' && c != 'b' && c != 'i' && c != 'o') ||
        (c in '0'..'9' && c != '1')

/** True when [value] has the exact length and case-insensitive ASCII Bech32 shape of a full `npub1…` string. */
internal fun matchesFullNpubShape(value: String): Boolean {
    val hasPrefix =
        value.length == CANONICAL_NPUB_LENGTH &&
            value.regionMatches(0, NPUB_PREFIX, 0, NPUB_PREFIX.length, ignoreCase = true)
    var valid = hasPrefix
    var i = NPUB_PREFIX.length
    while (valid && i < CANONICAL_NPUB_LENGTH) {
        val c = value[i]
        val folded = if (c in 'A'..'Z') c.lowercaseChar() else c
        valid = isNpubBodyChar(folded)
        i++
    }
    return valid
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
    val hasValidStart =
        atIndex >= 0 &&
            prefixEnd < text.length &&
            text.regionMatches(atIndex, MENTION_CHIP_PREFIX, 0, MENTION_CHIP_PREFIX.length)
    if (!hasValidStart || !isNpubBodyChar(text[prefixEnd])) return -1
    var end = prefixEnd + 1
    while (end < text.length && isNpubBodyChar(text[end])) end++
    return end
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
    val inBounds = end > MENTION_CHIP_PREFIX.length && end <= text.length
    // Greedy chip match: if another body character follows [end], the chip extends past [end].
    val stopsAtEnd = inBounds && (end == text.length || !isNpubBodyChar(text[end]))
    if (!stopsAtEnd || !isNpubBodyChar(text[end - 1])) return null
    var i = end - 1
    while (i > 0 && isNpubBodyChar(text[i - 1])) i--
    val start = i - MENTION_CHIP_PREFIX.length
    val hasBoundary = start == 0 || (start > 0 && text[start - 1].isWhitespace())
    val hasPrefix =
        hasBoundary && text.regionMatches(start, MENTION_CHIP_PREFIX, 0, MENTION_CHIP_PREFIX.length)
    return if (hasPrefix) start until end else null
}

/** Builds transformed mention text for [ranges] in [text] in a single pass without intermediate substrings. */
internal fun buildMentionVisualText(
    text: String,
    ranges: List<IntRange>,
    candidatesByNpub: Map<String, MentionComposer.Candidate>,
): MentionComposer.ChipVisualText {
    if (ranges.isEmpty()) return MentionComposer.ChipVisualText(text, emptyList(), text.length)
    val transformed = StringBuilder(text.length)
    val transformedRanges = ArrayList<MentionComposer.ChipVisualRange>(ranges.size)
    var sourceOffset = 0
    for (range in ranges) {
        transformed.append(text, sourceOffset, range.first)
        val transformedStart = transformed.length
        // mentionChipRanges only matches lowercase `@npub1[ac-hj-np-z02-9]+`, so `npub` is already lowercase.
        val npub = text.substring(range.first + 1, range.last + 1)
        transformed.append(formatMentionChipDisplayLabel(npub, candidatesByNpub[npub]?.displayName))
        transformedRanges.add(MentionComposer.ChipVisualRange(range, transformedStart until transformed.length))
        sourceOffset = range.last + 1
    }
    transformed.append(text, sourceOffset, text.length)
    return MentionComposer.ChipVisualText(transformed.toString(), transformedRanges, text.length)
}

/** Presents a resolved name or a shortened public key with the mention prefix. */
internal fun formatMentionChipDisplayLabel(
    npub: String,
    displayName: String?,
): String {
    val resolvedName = displayName?.trim()?.removePrefix("@")
    val useFallback =
        resolvedName.isNullOrBlank() ||
            resolvedName.equals(npub, ignoreCase = true) ||
            matchesFullNpubShape(resolvedName)
    return if (useFallback) "@${IdentityFormatter.short(npub, prefix = 8, suffix = 0)}" else "@$resolvedName"
}
