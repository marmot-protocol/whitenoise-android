package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A finished recording keeps ambiguous steady PCM while allowing later speech to be recognized. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationSteadyPiecesTest : ConversationDictationRecordedAudioHarness() {
    /** Steady but loud audio can mask speech. After finishing it stays for Retry if no words come back. */
    @Test
    fun aSteadyLoudPieceStaysForRetryAfterPasteOrSend() {
        for (mode in ConversationDictationDeliveryMode.entries) {
            val f = recording(audioWithLoudFinalPiece())
            finish(f, mode)
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            answerPieces(f, dictationWords(20))
            f.scheduler.advanceBy(RESTART_MILLIS)
            val audio = checkNotNull(f.platform.session.callerAudioRequest()).chunk.pcm.copyOf()

            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            answerPieces(f, null, null)

            assertEquals(dictationWords(20), assertKeptForRetry(f).retainedTranscript)
            val buffer = checkNotNull(f.platform.audioBuffer)
            val retained = checkNotNull(buffer.peekNext(followingBytes = 0))
            assertArrayEquals(audio, retained.pcm)
        }
    }

    /** A first-pass ending can supply text without proving that audio buried in a steady tail was heard. */
    @Test
    fun aLoudFinalPieceKeepsAudioEvenWithFirstPassWords() {
        val opening = "meet me at the north"
        val firstPass = "$opening gate"
        for (mode in ConversationDictationDeliveryMode.entries) {
            val f = recording(audioWithLoudFinalPiece())
            finish(f, mode)
            f.platform.listener.onResult(firstPass)
            answerPieces(f, opening)
            f.scheduler.advanceBy(RESTART_MILLIS)
            val tail = checkNotNull(f.platform.session.callerAudioRequest()).chunk
            val audio = tail.pcm.copyOf()

            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            answerPieces(f, null, null)

            assertEquals(firstPass, assertKeptForRetry(f).retainedTranscript)
            val buffer = checkNotNull(f.platform.audioBuffer)
            val retained = checkNotNull(buffer.peekNext(followingBytes = 0))
            assertEquals(tail.chunkId, retained.chunkId)
            assertArrayEquals(audio, retained.pcm)
        }
    }

    /** Quiet audio before the first words can use the level of speech recognized later. */
    @Test
    fun aQuietOpeningPieceLetsLaterWordsSetTheVoiceLevel() {
        for (mode in ConversationDictationDeliveryMode.entries) {
            val room = dictationPcm(List(200) { ROOM_AMPLITUDE })
            val f = recording(room + dictationSpeech(40))
            finish(f, mode)
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)

            answerPieces(f, null, null, null, dictationWords(35), dictationWords(35, 35))

            assertDelivered(f, dictationWords(70), mode)
        }
    }

    /** Later speech stays available while a loud middle piece waits for explicit Retry. */
    @Test
    fun aLoudMiddlePieceKeepsLaterWordsAndCanBeRetriedInOrder() {
        for (mode in ConversationDictationDeliveryMode.entries) {
            val f = recording(speechAroundFan())
            finish(f, mode)
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            answerPieces(f, dictationWords(35))
            f.scheduler.advanceBy(RESTART_MILLIS)
            val middle = checkNotNull(f.platform.session.callerAudioRequest()).chunk
            val audio = middle.pcm.copyOf()

            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            answerPieces(f, null, null, dictationWords(35, 70))

            assertEquals(
                dictationWords(35) + " " + dictationWords(35, 70),
                assertKeptForRetry(f).retainedTranscript,
            )
            f.controller.retry()
            f.scheduler.advanceBy(RESTART_MILLIS)
            val retried = checkNotNull(f.platform.session.callerAudioRequest()).chunk
            assertEquals(middle.chunkId, retried.chunkId)
            assertArrayEquals(audio, retried.pcm)
            f.platform.listener.onResult(dictationWords(35, 35))

            assertDelivered(f, dictationWords(105))
        }
    }

    /** Two ambiguous opening pieces are retained and returned in their original order. */
    @Test
    fun twoHeldSteadyPiecesResumeInOrder() {
        val fan = dictationPcm(List(400) { FAN })
        val f = recording(fan + dictationSpeech(20, voice = 8_000, room = FAN))
        finish(f)
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)

        answerPieces(f, null, null, null, null, null, null, dictationWords(35, 70))

        assertEquals(dictationWords(35, 70), assertKeptForRetry(f).retainedTranscript)
        f.controller.retry()
        answerPieces(f, dictationWords(35), dictationWords(35, 35))

        assertDelivered(f, dictationWords(105))
    }

    /** Speech in a subsequent request survives repeated blanks and Retry recovers the full draft without sending. */
    @Test
    fun aHeldSteadyPieceLetsTheNextRequestFinishBeforeRetry() {
        for (mode in ConversationDictationDeliveryMode.entries) {
            val f = recording(speechAroundFan())
            capture(f, dictationSpeech(12))
            finish(f, mode)
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            answerPieces(f, dictationWords(35))
            f.scheduler.advanceBy(RESTART_MILLIS)
            val middle = checkNotNull(f.platform.session.callerAudioRequest()).chunk
            val audio = middle.pcm.copyOf()

            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            val laterWords = dictationWords(24, 105)
            answerPieces(f, null, null, dictationWords(35, 70), laterWords)

            val retained = listOf(dictationWords(35), dictationWords(35, 70), laterWords).joinToString(" ")
            assertEquals(retained, assertKeptForRetry(f).retainedTranscript)
            f.controller.retry()
            f.scheduler.advanceBy(RESTART_MILLIS)
            val retried = checkNotNull(f.platform.session.callerAudioRequest()).chunk
            assertEquals(middle.chunkId, retried.chunkId)
            assertArrayEquals(audio, retried.pcm)
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            answerPieces(f, null, null)
            assertEquals(retained, assertKeptForRetry(f).retainedTranscript)

            f.controller.retry()
            answerPieces(f, dictationWords(35, 35))
            assertDelivered(f, dictationWords(129))
        }
    }

    /** The first transcript can supply opening words which still precede words recovered from the middle. */
    @Test
    fun retryOfTheMiddlePieceKeepsFirstPassWordsAtTheStart() {
        for (mode in ConversationDictationDeliveryMode.entries) {
            val f = recording(speechAroundFan())
            val opening = dictationWords(5)
            val middle = dictationWords(35, 35)
            val ending = dictationWords(35, 70)
            finish(f, mode)
            f.platform.listener.onResult(opening)
            answerPieces(f, null, null, null, null, null, null, ending)

            assertEquals("$opening $ending", assertKeptForRetry(f).retainedTranscript)
            f.controller.retry()
            answerPieces(f, middle)

            assertDelivered(f, "$opening $middle $ending")
        }
    }

    /** Words already aligned to a held piece stay in their original place when Retry confirms them. */
    @Test
    fun retryOfTheMiddlePieceKeepsAlreadyRecognizedWordsOnce() = assertRetryCombinesMiddleAndFirstReading("")

    @Test
    fun retryOfTheMiddlePieceKeepsNewWordsWithoutRepeatingTheKnownPassage() {
        assertRetryCombinesMiddleAndFirstReading(" extra")
    }

    /** A later reading of a word in a confirmed passage keeps both versions without repeating the shared words. */
    @Test
    fun retryOfTheMiddlePieceKeepsBothReadingsOfAChangedWord() {
        val f = recording(speechAroundFan())
        val opening = "we should meet at noon"
        val ending = "then drive home"
        val firstPass = "$opening bring the signed contract and both keys $ending"
        finish(f)
        f.platform.listener.onResult(firstPass)
        answerPieces(f, null, null, null, null, null, null, ending)
        assertEquals(firstPass, assertKeptForRetry(f).retainedTranscript)

        f.controller.retry()
        answerPieces(f, "bring the sealed contract and both keys")

        assertDelivered(f, "$opening bring the sealed signed contract and both keys $ending")
    }

    private fun assertRetryCombinesMiddleAndFirstReading(addition: String) {
        val f = recording(speechAroundFan())
        val opening = dictationWords(5)
        val middle = dictationWords(6, 35)
        val ending = dictationWords(6, 70)
        val firstPass = "$opening $middle $ending"
        finish(f)
        f.platform.listener.onResult(firstPass)
        answerPieces(f, null, null, null, null, null, null, ending)
        assertEquals(firstPass, assertKeptForRetry(f).retainedTranscript)

        f.controller.retry()
        answerPieces(f, "$middle$addition")

        assertDelivered(f, "$opening $middle$addition $ending")
    }

    /** A later occurrence of the opening words does not replace the first occurrence. */
    @Test
    fun retryOfTheMiddlePieceKeepsBothOccurrencesOfTheOpeningWords() {
        val f = recording(speechAroundFan())
        val repeated = dictationWords(5)
        val ending = dictationWords(35, 70)
        finish(f)
        f.platform.listener.onResult(repeated)
        answerPieces(f, null, null, null, null, null, null, ending)
        assertEquals("$repeated $ending", assertKeptForRetry(f).retainedTranscript)

        f.controller.retry()
        answerPieces(f, repeated)

        assertDelivered(f, "$repeated $repeated $ending")
    }

    /** A recognized opening cannot confirm where a repeated phrase belongs without a right anchor. */
    @Test
    fun retryOfTheSteadyMiddlePieceKeepsARepeatedPhraseAfterARecognizedOpening() {
        val f = recording(speechAroundFan())
        val opening = "please go outside right now"
        val repeated = "check the door"
        val ending = "then meet us in the garden"
        finish(f)
        f.platform.listener.onResult("$opening $repeated")
        answerPieces(f, opening, null, null, null, ending)
        assertKeptForRetry(f)

        f.controller.retry()
        answerPieces(f, repeated)

        assertDelivered(f, "$opening $repeated $repeated $ending")
    }

    @Test
    fun retryOfTheSteadyMiddlePieceCombinesWordsWhenTheEndingConfirmsTheirPosition() {
        val f = recording(speechAroundFan())
        val opening = "please go outside right now"
        val middle = "bring the signed contract and both keys"
        val ending = "then meet us in the garden"
        finish(f)
        f.platform.listener.onResult("$opening $middle $ending")
        answerPieces(f, opening, null, null, null, ending)
        assertKeptForRetry(f)

        f.controller.retry()
        answerPieces(f, "bring the sealed contract and both keys")

        assertDelivered(f, "$opening bring the sealed signed contract and both keys $ending")
    }

    /** A matching ending cannot place the words that precede it in two different pieces. */
    @Test
    fun retryKeepsAnUnconfirmedOpeningBeforeNewWordsWithAUniqueTrailingAnchor() {
        val f = recording(speechAroundFan())
        val saved = "wait by the office tomorrow bring the signed contract and both keys"
        val ending = "then drive home"
        finish(f)
        f.platform.listener.onResult("$saved $ending")
        answerPieces(f, null, null, null, null, null, null, ending)
        assertEquals("$saved $ending", assertKeptForRetry(f).retainedTranscript)

        f.controller.retry()
        answerPieces(f, "call Alex tomorrow bring the sealed contract and both keys")

        assertDelivered(
            f,
            "wait by the office tomorrow bring the signed " +
                "call Alex tomorrow bring the sealed contract and both keys $ending",
        )
    }

    @Test
    fun retryKeepsTheSavedOpeningWhenTheRecoveredMiddleRepeatsItsAnchorTwice() {
        val f = recording(speechAroundFan())
        val opening = "please bring the signed contract"
        val ending = "then drive home"
        val middle = "$opening before lunch, $opening after lunch"
        finish(f)
        val firstPass = "wait for me at the gate $opening"
        f.platform.listener.onResult("$firstPass $ending")
        answerPieces(f, null, null, null, null, null, null, ending)
        assertEquals("$firstPass $ending", assertKeptForRetry(f).retainedTranscript)

        f.controller.retry()
        answerPieces(f, middle)

        assertDelivered(f, "$firstPass $middle $ending")
    }

    @Test
    fun retryOfTheMiddlePieceKeepsAPhraseRepeatedFromTheOpening() = assertRetryKeepsRepeatedPhrase(knownEnding = false)

    @Test
    fun retryKeepsShortRepeatedPhraseWithAKnownEnding() = assertRetryKeepsRepeatedPhrase(knownEnding = true)

    private fun assertRetryKeepsRepeatedPhrase(knownEnding: Boolean) {
        val f = recording(speechAroundFan())
        val opening = "please call me"
        val middle = "call me at five"
        val ending = dictationWords(if (knownEnding) 6 else 35, 70)
        finish(f)
        f.platform.listener.onResult(if (knownEnding) "$opening $ending" else opening)
        answerPieces(f, null, null, null, null, null, null, ending)
        assertEquals("$opening $ending", assertKeptForRetry(f).retainedTranscript)

        f.controller.retry()
        answerPieces(f, middle)

        assertDelivered(f, "$opening $middle $ending")
    }

    /** The last piece has steady PCM above the finished-recording peak limit. */
    private fun audioWithLoudFinalPiece(): ByteArray {
        val speech = dictationSpeech(16, voice = 6_000, room = FAN)
        return speech + dictationPcm(List(240) { FAN })
    }

    private fun speechAroundFan(): ByteArray {
        val speech = dictationSpeech(20, voice = 8_000, room = 1_600)
        return speech + dictationPcm(List(200) { FAN }) + speech
    }

    private companion object {
        const val FAN = 1_500
    }
}
