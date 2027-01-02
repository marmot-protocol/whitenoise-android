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

/** Whether any cut needed an estimate from audio near that cut. */
internal enum class ConversationDictationPauseEvidence { RequestBackground, NearbyBackground }

internal data class ConversationDictationAudioSplit(
    val pieces: List<ConversationDictationAudioChunk>,
    val pauseEvidence: ConversationDictationPauseEvidence,
)

/**
 * Splits one chunk into consecutive pieces of about 20 seconds, each cut at the quietest moment near its end.
 * Null means that the chunk is too short, a pause is missing or [memory] has no room for the plan or copies.
 * After a successful split the caller wipes the original.
 */
internal fun ConversationDictationAudioChunk.splitIntoPieces(
    memory: ConversationDictationAudioMemory,
    nextChunkId: () -> Long,
): ConversationDictationAudioSplit? {
    if (!isLongEnoughToSplit) return null
    return try {
        val levels = memory.describe(conversationDictationFrameLevels(pcm))
        val ordered = memory.describe(levels.sortedArray())
        val quietLimit = ordered.pauseLevelLimit(CUT_REQUEST_VOICE_SHARE, CUT_VOICE_OVER_PAUSE)
        val pieceFrames = PIECE_SECONDS * LEVEL_FRAMES_PER_SECOND
        val count = maxOf(2, (levels.size + pieceFrames / 2) / pieceFrames)
        val cuts =
            (1 until count).map {
                quietestCut(levels, levels.size * it / count, quietLimit) ?: return null
            }
        val edges = listOf(0) + cuts.map { (it + CUT_QUIET_FRAMES / 2) * DICTATION_LEVEL_FRAME_BYTES } + pcm.size
        val pieces = edges.zipWithNext { start, end -> splitPiece(memory, nextChunkId, start, end) }
        val pauseEvidence =
            if (cuts.any { levels.pausePeak(it) >= quietLimit }) {
                ConversationDictationPauseEvidence.NearbyBackground
            } else {
                ConversationDictationPauseEvidence.RequestBackground
            }
        ConversationDictationAudioSplit(pieces, pauseEvidence)
    } catch (_: OutOfMemoryError) {
        null
    }
}

private fun ConversationDictationAudioChunk.splitPiece(
    memory: ConversationDictationAudioMemory,
    nextChunkId: () -> Long,
    start: Int,
    end: Int,
): ConversationDictationAudioChunk {
    val piece = pcm.copyInto(memory.allocate(end - start), startIndex = start, endIndex = end)
    return memory.describe(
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

/** Estimates a pause from the quieter frames only when they are distinct from the typical voice level. */
private fun FloatArray.pauseLevelLimit(
    voiceShare: Int,
    voiceOverRoom: Float,
): Float {
    val room = dictationRoomLevel()
    val voice = this[lastIndex - size / voiceShare]
    if (room * voiceOverRoom >= voice) return CUT_QUIET_FLOOR
    return maxOf(CUT_QUIET_FLOOR, minOf(room * CUT_VOICE_OVER_PAUSE, voice / CUT_VOICE_OVER_PAUSE))
}

/** The start of the quietest pause within a few seconds of [frame], if one is audible. */
private fun quietestCut(
    levels: FloatArray,
    frame: Int,
    quietLimit: Float,
): Int? {
    val reach = minOf(CUT_SEARCH_SECONDS * LEVEL_FRAMES_PER_SECOND, levels.size / CUT_SEARCH_SECONDS)
    val first = (frame - reach).coerceAtLeast(0)
    val last = (frame + reach).coerceAtMost(levels.size - CUT_QUIET_FRAMES)
    val quietest = (first..last).minBy(levels::pausePeak)
    val peak = levels.pausePeak(quietest)
    if (peak < quietLimit) return quietest
    val nearby = levels.copyOfRange(first, last + CUT_QUIET_FRAMES).apply { sort() }
    return quietest.takeIf { peak < nearby.pauseLevelLimit(CUT_NEARBY_VOICE_SHARE, VOICE_OVER_ROOM) }
}

private fun FloatArray.pausePeak(start: Int): Float = (start until start + CUT_QUIET_FRAMES).maxOf { this[it] }
