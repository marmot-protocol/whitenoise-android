package dev.ipf.whitenoise.android.core

import java.util.Locale

/** Builds transformed mention text for [ranges] in [text] in a single pass without intermediate substrings. */
internal fun buildMentionVisualText(
    text: String,
    ranges: List<IntRange>,
    candidatesByNpub: Map<String, MentionComposer.Candidate>,
): MentionComposer.ChipVisualText {
    if (ranges.isEmpty()) {
        return MentionComposer.ChipVisualText(text = text, ranges = emptyList(), originalLength = text.length)
    }
    val transformed = StringBuilder(text.length)
    val transformedRanges = ArrayList<MentionComposer.ChipVisualRange>(ranges.size)
    var sourceOffset = 0
    for (range in ranges) {
        transformed.append(text, sourceOffset, range.first)
        val transformedStart = transformed.length
        val npub = text.substring(range.first + 1, range.last + 1)
        val displayName = (candidatesByNpub[npub] ?: candidatesByNpub[npub.lowercase(Locale.ROOT)])?.displayName
        transformed.append(formatMentionChipDisplayLabel(npub, displayName))
        val transformedEnd = transformed.length
        transformedRanges.add(
            MentionComposer.ChipVisualRange(
                original = range,
                transformed = transformedStart until transformedEnd,
            ),
        )
        sourceOffset = range.last + 1
    }
    transformed.append(text, sourceOffset, text.length)
    return MentionComposer.ChipVisualText(
        text = transformed.toString(),
        ranges = transformedRanges,
        originalLength = text.length,
    )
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
    return if (useFallback) {
        "@${IdentityFormatter.short(npub, prefix = 8, suffix = 0)}"
    } else {
        "@$resolvedName"
    }
}
