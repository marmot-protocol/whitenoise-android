package dev.ipf.whitenoise.android.media

private const val MAX_SAFE_DISPLAY_NAME_CHARS = 120
private const val MAX_SAFE_DISPLAY_NAME_BYTES = 255
private const val MAX_SAFE_DISPLAY_EXTENSION_CHARS = 24
private const val UTF8_1_BYTE_MAX = 0x7F
private const val UTF8_2_BYTE_MAX = 0x7FF
private const val UTF8_3_BYTE_MAX = 0xFFFF
private const val UTF8_2_BYTES = 2
private const val UTF8_3_BYTES = 3
private const val UTF8_4_BYTES = 4

/**
 * Clamps a sanitized basename to both the UI character ceiling and MDK V2's 255 UTF-8 byte limit while
 * preserving its file extension and never splitting a Unicode code point or UTF-16 surrogate pair.
 */
internal fun clampSafeDisplayName(
    name: String,
    fallback: String,
): String {
    val clamped =
        if (name.length <= MAX_SAFE_DISPLAY_NAME_CHARS && utf8BoundBytes(name) <= MAX_SAFE_DISPLAY_NAME_BYTES) {
            name
        } else {
            clampDisplayNameParts(name)
        }
    return clamped
        .trim()
        .takeUnless { it.isBlank() || it == "." || it == ".." }
        ?: takeWithinLimits(fallback, MAX_SAFE_DISPLAY_NAME_CHARS, MAX_SAFE_DISPLAY_NAME_BYTES)
            .ifBlank { "file" }
}

/** Splits a filename into stem and extension when present, clamping each part on code-point boundaries. */
private fun clampDisplayNameParts(name: String): String {
    val dot = name.lastIndexOf('.')
    if (dot <= 0 || dot == name.lastIndex) {
        return takeWithinLimits(name, MAX_SAFE_DISPLAY_NAME_CHARS, MAX_SAFE_DISPLAY_NAME_BYTES)
    }
    val extension =
        takeWithinLimits(
            name.substring(dot),
            MAX_SAFE_DISPLAY_EXTENSION_CHARS + 1,
            MAX_SAFE_DISPLAY_NAME_BYTES - UTF8_4_BYTES,
        )
    val stemCharLimit = (MAX_SAFE_DISPLAY_NAME_CHARS - extension.length).coerceAtLeast(1)
    val stemByteLimit = (MAX_SAFE_DISPLAY_NAME_BYTES - utf8BoundBytes(extension)).coerceAtLeast(1)
    val stem = takeWithinLimits(name.substring(0, dot), stemCharLimit, stemByteLimit)
    return if (stem.isEmpty()) extension else stem + extension
}

/**
 * Returns the longest code-point-aligned prefix of [text] within [maxChars] UTF-16 units and [maxBytes] UTF-8 bytes.
 */
private fun takeWithinLimits(
    text: String,
    maxChars: Int,
    maxBytes: Int,
): String {
    var index = 0
    var bytes = 0
    while (index < text.length) {
        val codePoint = Character.codePointAt(text, index)
        val charCount = Character.charCount(codePoint)
        val byteCount = codePointUtf8BoundBytes(codePoint)
        if (index + charCount > maxChars || bytes + byteCount > maxBytes) break
        index += charCount
        bytes += byteCount
    }
    return text.substring(0, index)
}

/** Upper-bound UTF-8 byte count for [text], treating unpaired surrogates conservatively as 3-byte U+FFFD. */
private fun utf8BoundBytes(text: String): Int {
    var index = 0
    var bytes = 0
    while (index < text.length) {
        val codePoint = Character.codePointAt(text, index)
        bytes += codePointUtf8BoundBytes(codePoint)
        index += Character.charCount(codePoint)
    }
    return bytes
}

/** UTF-8 byte width of one Unicode code point, counting unpaired surrogates conservatively as 3-byte U+FFFD. */
private fun codePointUtf8BoundBytes(codePoint: Int): Int =
    when {
        codePoint <= UTF8_1_BYTE_MAX -> 1
        codePoint <= UTF8_2_BYTE_MAX -> UTF8_2_BYTES
        codePoint <= UTF8_3_BYTE_MAX -> UTF8_3_BYTES
        else -> UTF8_4_BYTES
    }
