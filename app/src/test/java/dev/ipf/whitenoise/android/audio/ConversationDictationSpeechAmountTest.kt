package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** How much text a recording must hold before its transcript counts as complete. */
class ConversationDictationSpeechAmountTest {
    /** Pauses between words do not count as voice. */
    @Test
    fun onlyAudioAboveTheRoomNoiseCountsAsVoice() {
        assertEquals(42f, voiceIn(dictationSpeech(60)).seconds, 0.01f)
        assertEquals(0f, voiceIn(dictationSpeech(60, voice = ROOM_AMPLITUDE)).seconds, 0f)
        assertEquals(0f, voiceIn(dictationSpeech(60, voice = 0, room = 0)).seconds, 0f)
        assertEquals(0f, voiceIn(ByteArray(10)).seconds, 0f)
    }

    /** Speech below the level that the recorder counts as speech still stands out from a quiet room. */
    @Test
    fun quietSpeechCounts() {
        assertEquals(42f, voiceIn(dictationSpeech(60, voice = 500, room = 40)).seconds, 0.01f)
    }

    /** Loud steady noise, such as a fan or a car, is a room level and not speech. */
    @Test
    fun steadyNoiseIsNotVoice() {
        assertEquals(0f, voiceIn(dictationSpeech(60, voice = 2_000, room = 1_500)).seconds, 0f)
    }

    /** The reported failure: a minute of speech with a few words of text. */
    @Test
    fun halfASentenceForAMinuteOfSpeechIsThin() {
        val minute = dictationSpeech(60)
        assertTrue(voiceIn(minute).saysMoreThan("So yesterday we went to the"))
        assertTrue(voiceIn(minute).saysMoreThan(""))
        assertTrue(voiceIn(minute).saysMoreThan(dictationWords(50)))
        assertFalse(voiceIn(minute).saysMoreThan(dictationWords(100)))
    }

    /** A few words, or a few words and a long pause, are a complete recording. */
    @Test
    fun shortSpeechIsNeverThin() {
        assertFalse(voiceIn(dictationSpeech(11)).saysMoreThan("Yes"))
        val oneSentence = dictationSpeech(8) + dictationPcm(List(500) { ROOM_AMPLITUDE })
        assertFalse(voiceIn(oneSentence).saysMoreThan("Yes"))
    }

    /** One Chinese or Korean character holds a syllable, so the same speech needs fewer of them. */
    @Test
    fun syllableScriptsNeedFewerCharacters() {
        assertEquals(5f, conversationDictationLetterCount("你好。"), 0f)
        assertEquals(5f, conversationDictationLetterCount("Hello!"), 0f)
        assertFalse(voiceIn(dictationSpeech(60)).saysMoreThan("天".repeat(170)))
        assertTrue(voiceIn(dictationSpeech(60)).saysMoreThan("天".repeat(80)))
    }

    /** One slammed door does not make a quiet voice loud. */
    @Test
    fun theVoiceLevelIsTheTypicalOneAndNotTheLoudest() {
        val door = dictationPcm(listOf(30_000))
        val quiet = voiceIn(dictationSpeech(60, voice = 500, room = 40)).referenceAfter(previousLevel = 0f)
        val withDoor = voiceIn(dictationSpeech(60, voice = 500, room = 40) + door).referenceAfter(previousLevel = 0f)
        assertTrue(quiet > 0f)
        assertEquals(quiet, withDoor, 0.001f)
        assertEquals(0f, voiceIn(dictationSpeech(60, voice = 0, room = 0)).referenceAfter(previousLevel = 0f), 0f)
    }

    /** Both limits have to hold: quiet for the app, and far below the voice of the same recording. */
    @Test
    fun roomNoiseIsQuietAndFarBelowTheVoice() {
        assertTrue(conversationDictationIsRoomNoise(peak = 0.004f, voiceLevel = 0.07f))
        assertTrue(conversationDictationIsRoomNoise(peak = 0.0199f, voiceLevel = 0.2f))
        assertFalse(conversationDictationIsRoomNoise(peak = 0.02f, voiceLevel = 0.9f))
        assertFalse(conversationDictationIsRoomNoise(peak = 0.015f, voiceLevel = 0.14f))
        assertFalse(conversationDictationIsRoomNoise(peak = 0.004f, voiceLevel = 0f))
    }

    /** A full heap ends the measurement and not the dictation. */
    @Test
    fun withoutMemoryNothingIsMeasured() {
        assertNull(conversationDictationVoice(dictationSpeech(1)) { throw OutOfMemoryError() })
    }

    /** The voice in [pcm], for which there is memory here. */
    private fun voiceIn(pcm: ByteArray) = checkNotNull(conversationDictationVoice(pcm))
}
