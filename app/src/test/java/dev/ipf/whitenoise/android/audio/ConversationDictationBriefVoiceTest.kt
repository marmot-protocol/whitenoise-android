package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A short recognized word constrains the earlier voice reference without raising it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationBriefVoiceTest : ConversationDictationRecordedAudioHarness() {
    /** A short first word or one after a phrase establishes enough contrast to release the room noise. */
    @Test
    fun aBriefRecognizedWordLetsQuietRoomNoiseSettle() {
        for (mode in ConversationDictationDeliveryMode.entries) {
            val room = dictationPcm(List(70) { if (it % 2 == 0) 40 else 20 })
            for (alreadyHeardPhrase in listOf(false, true)) {
                val (fixture, expected) = replayAfterBriefWord(room, mode, alreadyHeardPhrase)
                assertDelivered(fixture, expected, mode)
            }
        }
    }

    /** A short word's quieter edges must leave enough contrast for Paste and Send to finish. */
    @Test
    fun aBriefWordWithSoftEdgesLetsQuietRoomNoiseSettle() {
        val room = dictationPcm(List(70) { if (it % 2 == 0) 40 else 20 })
        for (mode in ConversationDictationDeliveryMode.entries) {
            for (middleFrames in 1..4) {
                val word = dictationPcm(listOf(40, 100) + List(middleFrames) { 600 } + listOf(100, 40))
                val (fixture, expected) = replayAfterBriefWord(room, mode, alreadyHeardPhrase = false, word = word)
                assertDelivered(fixture, expected, mode)
            }
        }
    }

    /** A quieter recognized word protects later quiet speech when the replay returns no new words. */
    @Test
    fun aBriefQuietWordLowersTheReferenceForLaterUnheardSpeech() {
        for (mode in ConversationDictationDeliveryMode.entries) {
            val quietWord = dictationPcm(List(2) { 170 })
            val room = dictationPcm(List(30) { if (it % 2 == 0) 40 else 20 })
            val (fixture, expected) = replayAfterBriefWord(room + quietWord + room, mode)

            assertEquals(expected, assertKeptForRetry(fixture).retainedTranscript)
        }
    }

    private fun replayAfterBriefWord(
        tail: ByteArray,
        mode: ConversationDictationDeliveryMode,
        alreadyHeardPhrase: Boolean = true,
        word: ByteArray = dictationPcm(listOf(40, 600, 600, 20, 40)),
    ): Pair<Fixture, String> {
        val firstAudio = if (alreadyHeardPhrase) dictationSpeech(12) else word
        val fixture = recording(firstAudio, ConversationDictationAudioChunkBuffer(sessionId = 1L))
        val first = dictationWords(18)
        if (alreadyHeardPhrase) {
            capture(fixture, word)
            assertTrue(fixture.platform.audioBuffer!!.sealCurrentIfAtLeast(word.size))
        }
        capture(fixture, tail)
        finish(fixture, mode)
        fixture.platform.listener.onResult(if (alreadyHeardPhrase) first else "yes")
        if (alreadyHeardPhrase) answerPieces(fixture, "yes")

        answerPieces(fixture, null, "yes")

        return fixture to if (alreadyHeardPhrase) "$first yes" else "yes"
    }
}
