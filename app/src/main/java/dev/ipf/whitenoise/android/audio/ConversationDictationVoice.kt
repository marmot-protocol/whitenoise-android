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

/** Finds sustained voice without letting a separate louder sound mask a quiet word. */
internal fun sustainedShortVoiceLevel(
    pcm: ByteArray,
    voiceFrames: List<Int>,
    threshold: Float,
): Float {
    val peaks = FloatArray(SHORT_VOICE_WINDOWS)
    var windowCount = 0
    var referenceLevel = Float.POSITIVE_INFINITY
    var runLevel = 0f
    var previousEnd = 0
    for (frame in voiceFrames) {
        val frameStart = frame * DICTATION_LEVEL_FRAME_BYTES
        for (start in frameStart until frameStart + DICTATION_LEVEL_FRAME_BYTES step SHORT_VOICE_WINDOW_BYTES) {
            val end = start + SHORT_VOICE_WINDOW_BYTES
            val level = conversationDictationFrameLevel(pcm, start, end)
            if (start != previousEnd || level < threshold) {
                if (runLevel > 0f) referenceLevel = minOf(referenceLevel, runLevel)
                runLevel = 0f
                windowCount = 0
            }
            if (level >= threshold) {
                peaks[windowCount % SHORT_VOICE_WINDOWS] = conversationDictationPcm16Peak(pcm, start, end)
                windowCount++
                // Room noise is measured by peak, so compare it with the lowest peak in this stretch.
                if (windowCount >= SHORT_VOICE_WINDOWS) runLevel = maxOf(runLevel, peaks.min())
            }
            previousEnd = end
        }
    }
    if (runLevel > 0f) referenceLevel = minOf(referenceLevel, runLevel)
    return if (referenceLevel.isFinite()) referenceLevel else 0f
}
