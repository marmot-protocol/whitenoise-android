package dev.ipf.whitenoise.android.audio

/** Steady noise varies less than this. Speech over it can stay below the limit above and still be understood. */
private const val STEADY_OVER_ROOM = 1.5f

/** A long piece has more chances for a loud noise sample than a single room frame. */
private const val STEADY_PEAK_OVER_ROOM = 2f

/** The two levels must be much steadier than ordinary room noise before a rise can explain possible speech. */
private const val ROOM_RISE_LEVEL_TOLERANCE = 1.1f
private const val MINIMUM_STEADY_FRAMES = CALLER_AUDIO_SAMPLE_RATE_HZ * 2 / DICTATION_LEVEL_FRAME_BYTES

/**
 * A rise in room level can look like sustained speech when measured against the quiet part of a request.
 * Both sides of the largest rise must stay steady, including within each frame. Keep audio if it cannot be measured.
 */
internal fun conversationDictationIsSteadyNoiseRise(pcm: ByteArray): Boolean {
    return try {
        val levels = conversationDictationFrameLevels(pcm)
        val rise =
            (MINIMUM_STEADY_FRAMES..levels.size - MINIMUM_STEADY_FRAMES)
                .maxByOrNull { levels[it] - levels[it - 1] } ?: return false
        val before = levels.copyOfRange(0, rise).apply { sort() }.dictationRoomLevel()
        val after = levels.copyOfRange(rise, levels.size).apply { sort() }.dictationRoomLevel()
        before > 0f &&
            after >= before * VOICE_OVER_ROOM &&
            conversationDictationIsSteadyNoise(pcm, levels, before, 0 until rise, atRoomLevelRise = true) &&
            conversationDictationIsSteadyNoise(pcm, levels, after, rise until levels.size, atRoomLevelRise = true)
    } catch (_: OutOfMemoryError) {
        false
    }
}

/** A brief peak must also stand out from other peaks in the room's quiet frames. */
internal fun conversationDictationIsSteadyNoise(
    pcm: ByteArray,
    levels: FloatArray,
    room: Float,
    frames: IntRange = levels.indices,
    atRoomLevelRise: Boolean = false,
): Boolean {
    val floor = if (atRoomLevelRise) room / ROOM_RISE_LEVEL_TOLERANCE else 0f
    val levelTolerance = if (atRoomLevelRise) ROOM_RISE_LEVEL_TOLERANCE else STEADY_OVER_ROOM
    val limit = room * levelTolerance
    if (frames.any { levels[it] >= limit }) return false
    val firstByte = frames.first * DICTATION_LEVEL_FRAME_BYTES
    val lastByte = if (frames.last == levels.lastIndex) pcm.size else (frames.last + 1) * DICTATION_LEVEL_FRAME_BYTES
    val window = DICTATION_LEVEL_FRAME_BYTES / 4
    val variesWithinFrame =
        (firstByte until lastByte step window).any { start ->
            val level = conversationDictationFrameLevel(pcm, start, minOf(start + window, lastByte))
            level < floor || level >= limit
        }
    if (variesWithinFrame) return false

    val roomPeaks =
        frames
            .filter { levels[it] <= room }
            .map { it * DICTATION_LEVEL_FRAME_BYTES }
            .map { conversationDictationPcm16Peak(pcm, it, it + DICTATION_LEVEL_FRAME_BYTES) }
            .sorted()
    val typicalPeak = roomPeaks[roomPeaks.size / 2]
    val peakTolerance = if (atRoomLevelRise) ROOM_RISE_LEVEL_TOLERANCE else STEADY_PEAK_OVER_ROOM
    return conversationDictationPcm16Peak(pcm, firstByte, lastByte) < typicalPeak * peakTolerance
}
