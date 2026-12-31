package dev.ipf.whitenoise.android.audio

/** A request below this length is not worth splitting. */
private const val MINIMUM_SPLIT_BYTES = 12 * CALLER_AUDIO_SAMPLE_RATE_HZ * 2
private const val PIECE_SECONDS = 20
private const val CUT_SEARCH_SECONDS = 4
private const val LEVEL_FRAMES_PER_SECOND = 10

/** A cut needs this many quiet readings in a row, so it falls between words. */
private const val CUT_QUIET_FRAMES = 3

/**
 * Splits one chunk into consecutive pieces of about 20 seconds, each cut at the quietest moment near its end.
 * Null means that the chunk is too short or that [memory] has no room for the plan or the copies. The caller wipes
 * the original.
 */
internal fun ConversationDictationAudioChunk.splitIntoPieces(
    memory: ConversationDictationAudioMemory,
    nextChunkId: () -> Long,
): List<ConversationDictationAudioChunk>? {
    if (pcm.size < MINIMUM_SPLIT_BYTES) return null
    return try {
        val levels = memory.describe(conversationDictationFrameLevels(pcm))
        val pieceFrames = PIECE_SECONDS * LEVEL_FRAMES_PER_SECOND
        val count = maxOf(2, (levels.size + pieceFrames / 2) / pieceFrames)
        val cuts = (1 until count).map { quietestCut(levels, levels.size * it / count) * DICTATION_LEVEL_FRAME_BYTES }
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

/** The middle of the quietest moment within a few seconds of [frame]. */
private fun quietestCut(
    levels: FloatArray,
    frame: Int,
): Int {
    val reach = minOf(CUT_SEARCH_SECONDS * LEVEL_FRAMES_PER_SECOND, levels.size / CUT_SEARCH_SECONDS)
    val first = (frame - reach).coerceAtLeast(0)
    val last = (frame + reach).coerceAtMost(levels.size - CUT_QUIET_FRAMES)
    return CUT_QUIET_FRAMES / 2 +
        (first..last).minBy { start -> (start until start + CUT_QUIET_FRAMES).sumOf { levels[it].toDouble() } }
}
