package dev.ipf.whitenoise.android.audio

/** A request below this length is not worth splitting. */
private const val MINIMUM_SPLIT_BYTES = 12 * CALLER_AUDIO_SAMPLE_RATE_HZ * 2
private const val PIECE_SECONDS = 20
private const val CUT_SEARCH_SECONDS = 4
private const val LEVEL_FRAMES_PER_SECOND = 10

/** A cut needs this many consecutive readings near the estimated background level. */
private const val CUT_QUIET_FRAMES = 3
private const val CUT_VOICE_OVER_PAUSE = 1.5f
private const val CUT_NEARBY_VOICE_SHARE = 4
private const val CUT_REQUEST_VOICE_SHARE = 8
private const val CUT_QUIET_FLOOR = 1f / CALLER_AUDIO_SHORT_FULL_SCALE

internal val ConversationDictationAudioChunk.isLongEnoughToSplit: Boolean get() = pcm.size >= MINIMUM_SPLIT_BYTES

/**
 * Splits one chunk into consecutive pieces of about 20 seconds, each cut at the quietest moment near its end.
 * Null means that the chunk is too short, a pause is missing or [memory] has no room for the plan or copies.
 * After a successful split the caller wipes the original.
 */
internal fun ConversationDictationAudioChunk.splitIntoPieces(
    memory: ConversationDictationAudioMemory,
    nextChunkId: () -> Long,
): List<ConversationDictationAudioChunk>? {
    if (!isLongEnoughToSplit) return null
    return try {
        val levels = memory.describe(conversationDictationFrameLevels(pcm))
        val ordered = memory.describe(levels.sortedArray())
        val quietLimit = ordered.pauseLevelLimit(CUT_REQUEST_VOICE_SHARE)
        val pieceFrames = PIECE_SECONDS * LEVEL_FRAMES_PER_SECOND
        val count = maxOf(2, (levels.size + pieceFrames / 2) / pieceFrames)
        val cuts =
            (1 until count).map {
                val cut = quietestCut(levels, levels.size * it / count, quietLimit) ?: return null
                cut * DICTATION_LEVEL_FRAME_BYTES
            }
        val edges = listOf(0) + cuts + pcm.size
        edges.zipWithNext { start, end ->
            val piece = pcm.copyInto(memory.allocate(end - start), startIndex = start, endIndex = end)
            memory.describe(
                copy(
                    chunkId = nextChunkId(),
                    firstSample = firstSample + start / 2L,
                    lastSampleExclusive = firstSample + end / 2L,
                    // The recorder counts any sample but zero as possible speech. A piece can lack that evidence.
                    hasSpeech = hasSpeech && piece.any { it != 0.toByte() },
                    pcm = piece,
                ),
            )
        }
    } catch (_: OutOfMemoryError) {
        null
    }
}

/**
 * Estimates a pause from the quieter frames only when they are distinct from the typical voice level.
 * A drop in volume alone cannot raise the limit.
 */
private fun FloatArray.pauseLevelLimit(voiceShare: Int): Float {
    val roomLimit = dictationRoomLevel() * CUT_VOICE_OVER_PAUSE
    val voice = this[lastIndex - size / voiceShare]
    if (roomLimit >= voice) return CUT_QUIET_FLOOR
    return maxOf(CUT_QUIET_FLOOR, minOf(roomLimit, voice / CUT_VOICE_OVER_PAUSE))
}

/** The middle of the quietest pause within a few seconds of [frame], if one is audible. */
private fun quietestCut(
    levels: FloatArray,
    frame: Int,
    quietLimit: Float,
): Int? {
    val reach = minOf(CUT_SEARCH_SECONDS * LEVEL_FRAMES_PER_SECOND, levels.size / CUT_SEARCH_SECONDS)
    val first = (frame - reach).coerceAtLeast(0)
    val last = (frame + reach).coerceAtMost(levels.size - CUT_QUIET_FRAMES)
    val nearby = levels.copyOfRange(first, last + CUT_QUIET_FRAMES).apply { sort() }
    val limit = maxOf(quietLimit, nearby.pauseLevelLimit(CUT_NEARBY_VOICE_SHARE))
    val quietest = (first..last).minBy { start -> (start until start + CUT_QUIET_FRAMES).maxOf { levels[it] } }
    val isPause = (quietest until quietest + CUT_QUIET_FRAMES).all { levels[it] < limit }
    return (quietest + CUT_QUIET_FRAMES / 2).takeIf { isPause }
}
