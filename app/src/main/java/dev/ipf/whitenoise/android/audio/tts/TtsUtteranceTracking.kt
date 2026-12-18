package dev.ipf.whitenoise.android.audio.tts

/** Per-generation submission, acceptance, early-start, and range-progress tracking for [TtsController]. */
internal class TtsUtteranceTracking {
    val rates = mutableMapOf<String, Float>()
    private var trackingGeneration: Long = -1L
    private val acceptedChunks = mutableSetOf<Int>()
    private val startedChunks = mutableSetOf<Int>()
    private val earlyStartedChunks = mutableSetOf<Int>()
    private var lastRangeStart: Int = -1

    fun clear() {
        rates.clear()
        trackingGeneration = -1L
        acceptedChunks.clear()
        startedChunks.clear()
        earlyStartedChunks.clear()
        lastRangeStart = -1
    }

    fun armAfterSubmit(
        watchdog: TtsPlaybackStallWatchdog,
        generation: Long,
        chunkIndex: Int,
        activeChunk: Boolean,
        reportsAsyncAcceptance: Boolean,
    ) {
        syncGeneration(generation)
        if (!reportsAsyncAcceptance) acceptedChunks.add(chunkIndex)
        if (!activeChunk || startedChunks.contains(chunkIndex)) return
        if (acceptedChunks.contains(chunkIndex)) {
            watchdog.armStartup(generation, chunkIndex)
        } else {
            watchdog.armHandOff(generation, chunkIndex)
        }
    }

    fun onAccepted(
        watchdog: TtsPlaybackStallWatchdog,
        generation: Long,
        chunkIndex: Int,
        activeChunk: Boolean,
    ) {
        syncGeneration(generation)
        acceptedChunks.add(chunkIndex)
        if (activeChunk && !startedChunks.contains(chunkIndex)) {
            watchdog.armStartup(generation, chunkIndex)
        }
    }

    fun markStarted(
        generation: Long,
        chunkIndex: Int,
    ) {
        syncGeneration(generation)
        acceptedChunks.add(chunkIndex)
        startedChunks.add(chunkIndex)
        earlyStartedChunks.remove(chunkIndex)
        lastRangeStart = -1
    }

    fun markEarlyStarted(
        generation: Long,
        chunkIndex: Int,
    ) {
        syncGeneration(generation)
        acceptedChunks.add(chunkIndex)
        earlyStartedChunks.add(chunkIndex)
    }

    fun armAfterAdvance(
        watchdog: TtsPlaybackStallWatchdog,
        generation: Long,
        nextIndex: Int,
        reportsAsyncAcceptance: Boolean,
        onPromoteEarlyStart: () -> Unit,
    ) {
        val earlyStarted = trackingGeneration == generation && earlyStartedChunks.remove(nextIndex)
        when {
            earlyStarted -> {
                markStarted(generation, nextIndex)
                onPromoteEarlyStart()
            }
            !reportsAsyncAcceptance || (trackingGeneration == generation && acceptedChunks.contains(nextIndex)) ->
                watchdog.armStartup(generation, nextIndex)
            else -> watchdog.armHandOff(generation, nextIndex)
        }
    }

    fun retireCompleted(
        generation: Long,
        indices: IntRange,
    ) {
        for (index in indices) {
            rates.remove(formatTtsUtteranceId(generation, index))
            if (trackingGeneration == generation) {
                acceptedChunks.remove(index)
                startedChunks.remove(index)
                earlyStartedChunks.remove(index)
            }
        }
        lastRangeStart = -1
    }

    fun advanceRangeStart(start: Int): Boolean {
        if (start <= lastRangeStart) return false
        lastRangeStart = start
        return true
    }

    private fun syncGeneration(generation: Long) {
        if (trackingGeneration != generation) {
            trackingGeneration = generation
            acceptedChunks.clear()
            startedChunks.clear()
            earlyStartedChunks.clear()
            lastRangeStart = -1
        }
    }
}

/** Prefix shared by every utterance identifier issued by [TtsPlaybackQueue]. */
private const val UTTERANCE_ID_PREFIX = "whitenoise.tts."
private const val MAX_DECIMAL_DIGIT = 9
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
            parseAsciiLong(id, dotIndex + 1, id.length)?.takeIf { it < chunkCount }?.toInt()
        } else {
            null
        }
    return parsed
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
                span.copy(spoken = TtsTextRange(span.spoken.start + prefix.length, span.spoken.end + prefix.length))
            },
        senderPrefix = TtsTextRange(0, prefix.length),
    )
}
