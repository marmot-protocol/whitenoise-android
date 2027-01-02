package dev.ipf.whitenoise.android.audio

import kotlin.math.max
import kotlin.math.sqrt

/** One reading of the level inside a PCM chunk. */
internal const val DICTATION_LEVEL_FRAME_BYTES = CALLER_AUDIO_SAMPLE_RATE_HZ / 10 * 2

/** A fifth of a recording is at most this loud, which is the room it was made in. */
private const val ROOM_LEVEL_SHARE = 0.2f
internal const val VOICE_OVER_ROOM = 2.2f

private const val MINIMUM_VOICE_LEVEL = 0.001f
private const val VOICE_OUTLIER_FRAMES = 2

/** Audio without a word must be this much quieter than the voice before it to be let go after the recording ended. */
private const val VOICE_OVER_UNHEARD = 10f

/** Shorter speech says too little about how much text it should have become. */
private const val MINIMUM_JUDGED_VOICE_SECONDS = 8f

/**
 * Tuned with the values above on one-minute requests made from 213 recordings in 14 languages, also quiet and noisy
 * ones, and checked on recordings that were kept out of the tuning. Clear speech: none of 840 complete transcripts
 * is flagged, but 77% of those that lost half of their words and 94% of those that lost 60% are.
 */
private const val MINIMUM_LETTERS_PER_VOICE_SECOND = 9f

/** A Chinese, Japanese or Korean character takes about as long to say as this many letters of an alphabet. */
private const val LETTERS_PER_SYLLABLE_CHARACTER = 2.5f

/** Root-mean-square level, 0..1, of each whole 100 ms of little-endian PCM16 [pcm]. */
internal fun conversationDictationFrameLevels(pcm: ByteArray): FloatArray =
    FloatArray(pcm.size / DICTATION_LEVEL_FRAME_BYTES) { frame ->
        val start = frame * DICTATION_LEVEL_FRAME_BYTES
        conversationDictationFrameLevel(pcm, start, start + DICTATION_LEVEL_FRAME_BYTES)
    }

/** RMS level of the PCM16 samples in the byte range [start, end). */
internal fun conversationDictationFrameLevel(
    pcm: ByteArray,
    start: Int,
    end: Int,
): Float {
    val samples = (end - start) / 2
    if (samples == 0) return 0f
    var energy = 0.0
    for (low in start until start + samples * 2 step 2) {
        val sample = (pcm[low].toInt() and 0xFF) or (pcm[low + 1].toInt() shl 8)
        energy += sample.toDouble() * sample
    }
    return sqrt(energy / samples).toFloat() / CALLER_AUDIO_SHORT_FULL_SCALE
}

/**
 * Finds the voice in [pcm]. The frame count is zero when nothing stands out. Null means there is no memory to measure.
 * A test replaces [levelsOf] to fail as a full heap does.
 */
internal fun conversationDictationVoice(
    pcm: ByteArray,
    levelsOf: (ByteArray) -> FloatArray = ::conversationDictationFrameLevels,
): ConversationDictationVoice? =
    try {
        findVoice(pcm, levelsOf(pcm))
    } catch (_: OutOfMemoryError) {
        null
    }

/** Compares the [levels] of [pcm] with its quietest fifth. */
private fun findVoice(
    pcm: ByteArray,
    levels: FloatArray,
): ConversationDictationVoice {
    val room = levels.sortedArray().dictationRoomLevel()
    val threshold = voiceThreshold(room)
    val voiceFrames = levels.indices.filter { levels[it] >= threshold }
    val steady = room > 0f && conversationDictationIsSteadyNoise(pcm, levels, room)
    val level =
        if (voiceFrames.size <= DICTATION_SHORT_VOICE_FRAMES) {
            sustainedShortVoiceLevel(pcm, voiceFrames, threshold)
        } else {
            val peaks =
                voiceFrames
                    .map { frame ->
                        val start = frame * DICTATION_LEVEL_FRAME_BYTES
                        conversationDictationPcm16Peak(pcm, start, start + DICTATION_LEVEL_FRAME_BYTES)
                    }.sorted()
            peaks[(peaks.size - VOICE_OUTLIER_FRAMES - 1) / 2]
        }
    return ConversationDictationVoice(voiceFrames.size, level, steady)
}

/** The quietest fifth of ordered [FloatArray] readings represents the room. */
internal fun FloatArray.dictationRoomLevel(): Float = getOrElse((size * ROOM_LEVEL_SHARE).toInt()) { 0f }

/** Whether [peak] is so far below the voice at [voiceLevel] that it can only be the room of the same recording. */
internal fun conversationDictationIsRoomNoise(
    peak: Float,
    voiceLevel: Float,
): Boolean = peak < CALLER_AUDIO_SPEECH_PEAK && peak * VOICE_OVER_UNHEARD <= voiceLevel

/** Length of [text] in letters, so that scripts with one character for each syllable compare with alphabets. */
internal fun conversationDictationLetterCount(text: String): Float =
    text
        .codePoints()
        .filter(Character::isLetterOrDigit)
        .toArray()
        .fold(0f) { sum, codePoint -> sum + if (isSyllableCharacter(codePoint)) LETTERS_PER_SYLLABLE_CHARACTER else 1f }

/** True when [text] is far too short for this voice, so the recognizer must have skipped a part of it. */
internal fun ConversationDictationVoice.saysMoreThan(text: String): Boolean =
    seconds >= MINIMUM_JUDGED_VOICE_SECONDS &&
        conversationDictationLetterCount(text) < seconds * MINIMUM_LETTERS_PER_VOICE_SECOND

private fun voiceThreshold(room: Float): Float = max(room * VOICE_OVER_ROOM, MINIMUM_VOICE_LEVEL)

/**
 * Counts 100 ms RMS frames that meet each part's threshold. A quieter part can lower a louder part's threshold
 * to 2% of full scale. Sustained ambient sound can qualify and retain audio for Retry. Sound below the measured
 * threshold can still settle with punctuation alone.
 */
internal fun ConversationDictationAudioRequest.hasEnoughVoiceForWords(): Boolean =
    try {
        val parts =
            pcmParts
                .map { conversationDictationFrameLevels(it.pcm) }
                .filter { it.isNotEmpty() }
                .map { levels -> levels to voiceThreshold(levels.sortedArray().dictationRoomLevel()) }
        val sharedThreshold = max(CALLER_AUDIO_SPEECH_PEAK, parts.minOfOrNull { it.second } ?: 0f)
        val frames =
            parts.sumOf { (levels, localThreshold) ->
                val threshold = minOf(localThreshold, sharedThreshold)
                levels.count { it >= threshold }
            }
        frames >= MINIMUM_JUDGED_VOICE_SECONDS * DICTATION_VOICE_FRAMES_PER_SECOND
    } catch (_: OutOfMemoryError) {
        // Keep the audio for another attempt when its speech cannot be measured.
        true
    }

/** Han, kana and Hangul characters stand for more speech than one letter. */
private fun isSyllableCharacter(codePoint: Int): Boolean =
    when (Character.UnicodeScript.of(codePoint)) {
        Character.UnicodeScript.HAN,
        Character.UnicodeScript.HIRAGANA,
        Character.UnicodeScript.KATAKANA,
        Character.UnicodeScript.HANGUL,
        -> true
        else -> false
    }
