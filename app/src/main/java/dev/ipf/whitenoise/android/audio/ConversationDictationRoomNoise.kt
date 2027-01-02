package dev.ipf.whitenoise.android.audio

import kotlin.math.abs

/** Steady noise varies less than this. Speech over it can stay below the limit above and still be understood. */
private const val STEADY_OVER_ROOM = 1.5f

/** A long piece has more chances for a loud noise sample than a single room frame. */
private const val STEADY_PEAK_OVER_ROOM = 2f
private const val MINIMUM_ROOM_BYTES = CALLER_AUDIO_SAMPLE_RATE_HZ * 2
private const val ROOM_SAMPLE_WINDOW_BYTES = DICTATION_LEVEL_FRAME_BYTES / 4
private const val ROOM_AVERAGE_WINDOW_BYTES = DICTATION_LEVEL_FRAME_BYTES * 4
private const val ROOM_SHORT_TOLERANCE = 1.35f
private const val ROOM_AVERAGE_TOLERANCE = 1.15f
private const val ROOM_MINIMUM_PEAK_TOLERANCE = 1.1f
private const val ROOM_PEAK_SPREAD_FACTOR = 13f
private const val ROOM_PEAK_QUARTILE_DIVISOR = 4

/** Finds one sustained change in background level. Every sample is checked against the level on its side. */
internal fun conversationDictationIsSteadyNoiseChange(pcm: ByteArray): Boolean {
    return try {
        val levels = conversationDictationFrameLevels(pcm)
        val frameBytes = DICTATION_LEVEL_FRAME_BYTES
        val minimumFrames = MINIMUM_ROOM_BYTES / frameBytes
        val change =
            (minimumFrames..levels.size - minimumFrames)
                .maxByOrNull { abs(levels[it] - levels[it - 1]) }
                ?.takeIf { levels[it] != levels[it - 1] } ?: return false
        val before = levels.copyOfRange(0, change - 1).apply { sort() }.dictationRoomLevel()
        val after = levels.copyOfRange(change + 1, levels.size).apply { sort() }.dictationRoomLevel()
        val quieter = minOf(before, after)
        if (quieter > 0f && maxOf(before, after) >= quieter * VOICE_OVER_ROOM) {
            val edge = roomNoiseChangeSample(pcm, change * frameBytes, before, after)
            edge >= MINIMUM_ROOM_BYTES &&
                pcm.size - edge >= MINIMUM_ROOM_BYTES &&
                isSteadyRoomSection(pcm, 0, edge) &&
                isSteadyRoomSection(pcm, edge, pcm.size)
        } else {
            false
        }
    } catch (_: OutOfMemoryError) {
        false
    }
}

/** Refines the coarse edge at the geometric midpoint so quieter fan samples can stay on the louder side. */
private fun roomNoiseChangeSample(
    pcm: ByteArray,
    coarse: Int,
    before: Float,
    after: Float,
): Int {
    val geometricEnergyMidpoint = before * after
    val direction = if (after > before) 1 else -1
    val first = coarse - DICTATION_LEVEL_FRAME_BYTES
    val last = coarse + DICTATION_LEVEL_FRAME_BYTES
    var bestEdge = first
    var error = 0.0
    var bestError = error
    for (offset in first until last step 2) {
        val level = conversationDictationFrameLevel(pcm, offset, offset + 2)
        error += (level * level - geometricEnergyMidpoint) * direction
        if (error <= bestError) {
            bestError = error
            bestEdge = offset + 2
        }
    }
    return bestEdge
}

/** Compares local RMS and peaks with the measured distribution of the same background level. */
private fun isSteadyRoomSection(
    pcm: ByteArray,
    first: Int,
    end: Int,
): Boolean {
    val frames = (end - first) / DICTATION_LEVEL_FRAME_BYTES
    val levels = FloatArray(frames)
    val peaks = FloatArray(frames)
    for (frame in 0 until frames) {
        val start = first + frame * DICTATION_LEVEL_FRAME_BYTES
        val stop = start + DICTATION_LEVEL_FRAME_BYTES
        levels[frame] = conversationDictationFrameLevel(pcm, start, stop)
        peaks[frame] = conversationDictationPcm16Peak(pcm, start, stop)
    }
    levels.sort()
    peaks.sort()
    val level = levels[frames / 2]
    val peak = peaks[frames / 2]
    // Measure spread below the median to reduce the influence of occasional loud sounds.
    val lowerPeak = peaks[(frames - 1) / ROOM_PEAK_QUARTILE_DIVISOR]
    val peakLimit =
        minOf(
            peak * STEADY_PEAK_OVER_ROOM,
            maxOf(peak * ROOM_MINIMUM_PEAK_TOLERANCE, peak + (peak - lowerPeak) * ROOM_PEAK_SPREAD_FACTOR),
        )

    // Overlap the last window with the preceding one so a short remainder cannot skew the RMS.
    fun windowsAreSteady(
        window: Int,
        tolerance: Float,
    ): Boolean =
        (first until end step window).all { start ->
            val windowStart = minOf(start, end - window)
            val measured = conversationDictationFrameLevel(pcm, windowStart, windowStart + window)
            measured >= level / tolerance && measured < level * tolerance
        }

    return level > 0f &&
        conversationDictationPcm16Peak(pcm, first, end) < peakLimit &&
        windowsAreSteady(ROOM_SAMPLE_WINDOW_BYTES, ROOM_SHORT_TOLERANCE) &&
        windowsAreSteady(ROOM_AVERAGE_WINDOW_BYTES, ROOM_AVERAGE_TOLERANCE)
}

/** A brief peak must also stand out from other peaks in the room's quiet frames. */
internal fun conversationDictationIsSteadyNoise(
    pcm: ByteArray,
    levels: FloatArray,
    room: Float,
): Boolean {
    val limit = room * STEADY_OVER_ROOM
    if (levels.any { it >= limit }) return false
    val variesWithinFrame =
        (0 until pcm.size step ROOM_SAMPLE_WINDOW_BYTES).any { start ->
            conversationDictationFrameLevel(pcm, start, minOf(start + ROOM_SAMPLE_WINDOW_BYTES, pcm.size)) >= limit
        }
    if (variesWithinFrame) return false

    val roomPeaks =
        levels.indices
            .filter { levels[it] <= room }
            .map { it * DICTATION_LEVEL_FRAME_BYTES }
            .map { conversationDictationPcm16Peak(pcm, it, it + DICTATION_LEVEL_FRAME_BYTES) }
            .sorted()
    val typicalPeak = roomPeaks[roomPeaks.size / 2]
    return conversationDictationPcm16Peak(pcm) < typicalPeak * STEADY_PEAK_OVER_ROOM
}
