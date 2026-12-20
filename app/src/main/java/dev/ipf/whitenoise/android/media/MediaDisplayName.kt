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
 * stripping unpaired UTF-16 surrogates, preserving its file extension (up to 24 extension characters),
 * and never splitting a Unicode code point or UTF-16 surrogate pair.
 */
internal fun clampSafeDisplayName(
    name: String,
    fallback: String,
): String {
    val clean = stripUnpairedSurrogates(name)
    val clamped =
        if (clean.length <= MAX_SAFE_DISPLAY_NAME_CHARS && utf8Bytes(clean) <= MAX_SAFE_DISPLAY_NAME_BYTES) {
            clean
        } else {
            clampDisplayNameParts(clean)
        }
    return clamped.validDisplayNameOrNull()
        ?: takeWithinLimits(
            stripUnpairedSurrogates(fallback),
            MAX_SAFE_DISPLAY_NAME_CHARS,
            MAX_SAFE_DISPLAY_NAME_BYTES,
        ).validDisplayNameOrNull()
        ?: "file"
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
    val stemByteLimit = (MAX_SAFE_DISPLAY_NAME_BYTES - utf8Bytes(extension)).coerceAtLeast(1)
    val stem = takeWithinLimits(name.substring(0, dot), stemCharLimit, stemByteLimit)
    return if (stem.isEmpty()) extension else stem + extension
}

/** Trims a candidate filename and rejects blank or directory-traversal dot names. */
private fun String.validDisplayNameOrNull(): String? = trim().takeUnless { it.isBlank() || it == "." || it == ".." }

/** Removes unpaired UTF-16 surrogates so strict UniFFI UTF-8 encoding never rejects the filename. */
private fun stripUnpairedSurrogates(text: String): String {
    if (text.none(Char::isSurrogate)) return text
    val out = StringBuilder(text.length)
    var index = 0
    while (index < text.length) {
        val current = text[index]
        if (Character.isHighSurrogate(current) &&
            index + 1 < text.length &&
            Character.isLowSurrogate(text[index + 1])
        ) {
            out.append(current).append(text[index + 1])
            index += 2
        } else {
            if (!Character.isSurrogate(current)) out.append(current)
            index += 1
        }
    }
    return out.toString()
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
        val byteCount = codePointUtf8Bytes(codePoint)
        if (index + charCount > maxChars || bytes + byteCount > maxBytes) break
        index += charCount
        bytes += byteCount
    }
    return text.substring(0, index)
}

/** Exact UTF-8 byte count for a surrogate-validated [text]. */
private fun utf8Bytes(text: String): Int {
    var index = 0
    var bytes = 0
    while (index < text.length) {
        val codePoint = Character.codePointAt(text, index)
        bytes += codePointUtf8Bytes(codePoint)
        index += Character.charCount(codePoint)
    }
    return bytes
}

/** Exact UTF-8 byte width of one valid Unicode scalar value. */
private fun codePointUtf8Bytes(codePoint: Int): Int =
    when {
        codePoint <= UTF8_1_BYTE_MAX -> 1
        codePoint <= UTF8_2_BYTE_MAX -> UTF8_2_BYTES
        codePoint <= UTF8_3_BYTE_MAX -> UTF8_3_BYTES
        else -> UTF8_4_BYTES
    }
