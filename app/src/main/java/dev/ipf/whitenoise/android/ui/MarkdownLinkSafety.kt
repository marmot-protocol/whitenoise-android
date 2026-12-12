package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.core.ProfileSanitizer

private const val ZERO_WIDTH_NON_JOINER = 0x200C
private const val ZERO_WIDTH_JOINER = 0x200D
private const val VARIATION_SELECTOR_START = 0xFE00
private const val VARIATION_SELECTOR_END = 0xFE0F
private const val MONGOLIAN_FVS_START = 0x180B
private const val MONGOLIAN_FVS_END = 0x180D

// Cap label inspection cost so oversized attacker-chosen labels always fail closed without scanning.
private const val MAX_CLASSIFIED_LABEL_LENGTH = 512
private const val ASCII_PRINTABLE_MIN = 0x20
private const val ASCII_PRINTABLE_MAX = 0x7E

/**
 * Whether a labeled markdown link must route through [WebLinkConfirmation] (#5074):
 * every labeled link confirms unless its visible [labelText] is literally the ASCII `http(s)` URL
 * being opened (no unsafe/bidi/format characters, no non-ASCII/punycode host, and identical
 * canonical [destination]). Plain-word labels such as `[Verify your device](https://phish.example)`,
 * shortened host labels, path/query/scheme/port mismatches, and non-`http(s)` destinations (`mailto:`)
 * all confirm before opening.
 */
internal fun shouldConfirmMarkdownLink(
    labelText: String,
    destination: String,
): Boolean = labelText.length > MAX_CLASSIFIED_LABEL_LENGTH || !labelIsExactAsciiHttpUrl(labelText, destination)

private fun labelIsExactAsciiHttpUrl(
    labelText: String,
    destination: String,
): Boolean {
    val visibleLabel = ProfileSanitizer.stripUnsafe(labelText)
    if (visibleLabel != labelText || containsJoinerOrFormatChar(visibleLabel)) return false
    val trimmedLabel = visibleLabel.trim()
    val parsedDest = parsedOpenableMarkdownLink(destination)
    val parsedLabel = parsedOpenableMarkdownLink(trimmedLabel)
    val labelAuthority = parsedLabel?.effectiveAuthority
    val bothHttp = parsedDest?.effectiveAuthority != null && labelAuthority != null
    val exactAsciiMatch =
        bothHttp &&
            !hasPunycodeHostLabel(labelAuthority) &&
            trimmedLabel.all { it.code in ASCII_PRINTABLE_MIN..ASCII_PRINTABLE_MAX } &&
            parsedLabel.destination == parsedDest.destination
    return exactAsciiMatch
}

private fun hasPunycodeHostLabel(effectiveAuthority: String): Boolean {
    val hostPort = effectiveAuthority.substringAfter("://")
    val host = if (hostPort.startsWith('[')) hostPort else hostPort.substringBefore(':')
    return host.split('.').any { it.startsWith("xn--", ignoreCase = true) }
}

private fun containsJoinerOrFormatChar(value: String): Boolean {
    var i = 0
    while (i < value.length) {
        val cp = value.codePointAt(i)
        val isFormat =
            cp == ZERO_WIDTH_NON_JOINER ||
                cp == ZERO_WIDTH_JOINER ||
                Character.getType(cp) == Character.FORMAT.toInt()
        val isVariation =
            cp in VARIATION_SELECTOR_START..VARIATION_SELECTOR_END ||
                cp in MONGOLIAN_FVS_START..MONGOLIAN_FVS_END
        if (isFormat || isVariation) return true
        i += Character.charCount(cp)
    }
    return false
}
