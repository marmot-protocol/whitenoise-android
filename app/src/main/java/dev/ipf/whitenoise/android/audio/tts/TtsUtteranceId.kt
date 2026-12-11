package dev.ipf.whitenoise.android.audio.tts

/** Prefix shared by every utterance identifier issued by [TtsPlaybackQueue]. */
private const val UTTERANCE_ID_PREFIX = "whitenoise.tts."

private const val MAX_DECIMAL_DIGIT = 9
private const val DECIMAL_BASE = 10
private const val DECIMAL_BASE_LONG = 10L

/** Formats the generation-scoped utterance identifier passed to the speech engine. */
internal fun formatTtsUtteranceId(
    generation: Long,
    index: Int,
): String = "$UTTERANCE_ID_PREFIX$generation.$index"

/**
 * Parses `whitenoise.tts.<generation>.<index>` without regex allocation on hot `onRangeStart`
 * callbacks, returning the chunk index only when it matches [expectedGeneration] and falls in
 * `0 until chunkCount`.
 */
internal fun parseTtsUtteranceIndex(
    utteranceId: String?,
    expectedGeneration: Long,
    chunkCount: Int,
): Int? {
    val id = utteranceId?.takeIf { it.startsWith(UTTERANCE_ID_PREFIX) } ?: return null
    val prefixLen = UTTERANCE_ID_PREFIX.length
    val dotIndex = id.indexOf('.', prefixLen)
    val valid = dotIndex > prefixLen && dotIndex < id.lastIndex
    val parsed =
        if (valid && parseAsciiLong(id, prefixLen, dotIndex) == expectedGeneration) {
            parseAsciiInt(id, dotIndex + 1, id.length)
        } else {
            null
        }
    return parsed?.takeIf { it in 0 until chunkCount }
}

/** Parses a non-negative ASCII decimal [Long] from `[start, end)`, or null on invalid or overflowing input. */
private fun parseAsciiLong(
    text: String,
    start: Int,
    end: Int,
): Long? {
    var value = 0L
    for (index in start until end) {
        val digit = text[index] - '0'
        if (digit !in 0..MAX_DECIMAL_DIGIT || value > (Long.MAX_VALUE - digit) / DECIMAL_BASE_LONG) return null
        value = value * DECIMAL_BASE_LONG + digit
    }
    return value
}

/** Prepends [senderDisplayName] to [chunk] and shifts every visible span past the spoken prefix. */
internal fun prependTtsSenderPrefix(
    chunk: TtsChunk,
    senderDisplayName: String,
): TtsChunk {
    val prefix = "$senderDisplayName: "
    return chunk.copy(
        text = prefix + chunk.text,
        visibleSpans =
            chunk.visibleSpans.map { span ->
                span.copy(
                    spoken =
                        TtsTextRange(
                            span.spoken.start + prefix.length,
                            span.spoken.end + prefix.length,
                        ),
                )
            },
        senderPrefix = TtsTextRange(0, prefix.length),
    )
}

/** Parses a non-negative ASCII decimal [Int] from `[start, end)`, or null on invalid or overflowing input. */
private fun parseAsciiInt(
    text: String,
    start: Int,
    end: Int,
): Int? {
    var value = 0
    for (index in start until end) {
        val digit = text[index] - '0'
        if (digit !in 0..MAX_DECIMAL_DIGIT || value > (Int.MAX_VALUE - digit) / DECIMAL_BASE) return null
        value = value * DECIMAL_BASE + digit
    }
    return value
}
