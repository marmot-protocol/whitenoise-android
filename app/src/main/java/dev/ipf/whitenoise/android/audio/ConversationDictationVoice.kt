package dev.ipf.whitenoise.android.audio

internal const val DICTATION_SHORT_VOICE_FRAMES = 6
internal const val DICTATION_VOICE_FRAMES_PER_SECOND = 10f
private const val SHORT_VOICE_WINDOWS = 4
private const val SHORT_VOICE_WINDOW_BYTES = DICTATION_LEVEL_FRAME_BYTES / SHORT_VOICE_WINDOWS

/** The part of a recording that stands out from the room noise in it. */
internal class ConversationDictationVoice(
    val frames: Int,
    private val referenceLevel: Float,
    /** Whether even brief changes in level stay below the limit for steady noise. */
    val steady: Boolean,
) {
    val seconds: Float get() = frames / DICTATION_VOICE_FRAMES_PER_SECOND

    /** A sustained short word can establish a reference or lower one; a longer reading can also raise it. */
    fun referenceAfter(previousLevel: Float): Float =
        if (frames in 1..DICTATION_SHORT_VOICE_FRAMES && previousLevel > 0f) {
            minOf(previousLevel, referenceLevel)
        } else {
            referenceLevel
        }
}

/** Finds the strongest sustained 100 ms. Each run is limited by its quietest 25 ms, so a click cannot set the level. */
internal fun sustainedShortVoiceLevel(
    pcm: ByteArray,
    voiceFrames: List<Int>,
    threshold: Float,
): Float {
    val levels = FloatArray(SHORT_VOICE_WINDOWS)
    var windowCount = 0
    var referenceLevel = 0f
    var previousEnd = 0
    for (frame in voiceFrames) {
        val frameStart = frame * DICTATION_LEVEL_FRAME_BYTES
        for (start in frameStart until frameStart + DICTATION_LEVEL_FRAME_BYTES step SHORT_VOICE_WINDOW_BYTES) {
            val end = start + SHORT_VOICE_WINDOW_BYTES
            val level = conversationDictationFrameLevel(pcm, start, end)
            if (start != previousEnd || level < threshold) windowCount = 0
            if (level >= threshold) {
                levels[windowCount % SHORT_VOICE_WINDOWS] = level
                windowCount++
                if (windowCount >= SHORT_VOICE_WINDOWS) referenceLevel = maxOf(referenceLevel, levels.min())
            }
            previousEnd = end
        }
    }
    return referenceLevel
}
