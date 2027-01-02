package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Registered gate for a recognizer that reports success after it wrote only the start of a long request.
 *
 * The audio is deleted with an accepted transcript, so a text that cannot be complete is not accepted before the
 * same audio was heard once more in smaller requests. Text that was recognized never gets worse by that.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationHalfHeardRequestCoverageTest : ConversationDictationRecordedAudioHarness() {
    /** The reported failure: a minute of speech comes back as half a sentence, and nothing says it is not all. */
    @Test
    fun halfASentenceForAMinuteOfSpeechIsHeardAgainInPieces() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()

        f.platform.listener.onResult("w100000 w100001")
        assertEquals("", f.drafts.getValue(key()).text)
        answerPieces(f, dictationWords(35), dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
    }

    /** While the microphone stays open the words before and after the split request keep their places. */
    @Test
    fun wordsBeforeAndAfterTheSplitRequestKeepTheirOrder() {
        val f = recording(dictationSpeech(60))
        f.platform.listener.onResult(dictationWords(100))
        capture(f, dictationSpeech(60))
        f.scheduler.advanceBy(RESTART_MILLIS)

        f.platform.listener.onResult(dictationWords(3, 100))
        assertTrue(f.controller.captureInProgress)
        capture(f, dictationSpeech(10))
        f.scheduler.advanceBy(RESTART_MILLIS)
        answerPieces(f, dictationWords(35, 100), dictationWords(35, 135), dictationWords(35, 170))
        hearTheRest(f, dictationWords(15, 205))

        assertDelivered(f, dictationWords(220))
    }

    /** Pieces that turn out worse than the first transcript do not replace it. */
    @Test
    fun theFirstTranscriptWinsOverWorsePieces() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()

        f.platform.listener.onResult(dictationWords(40))
        answerPieces(f, "w100000", "w100015", "w100030")

        assertDelivered(f, dictationWords(40))
    }

    /** A thin piece is accepted: the same audio is never split twice, so this always ends. */
    @Test
    fun aPieceIsNotSplitAgain() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()

        f.platform.listener.onResult("w100000")
        answerPieces(f, "w100000 w100001", "w100002", "w100003")

        assertDelivered(f, "w100000 w100001 w100002 w100003")
        assertEquals(4, f.platform.sessions.size)
    }

    /** Losing the provider in the middle keeps the first transcript and the audio that is still unheard. */
    @Test
    fun aFailureBetweenPiecesKeepsTheTextAndTheAudio() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()
        f.platform.listener.onResult(dictationWords(40))
        f.scheduler.advanceBy(RESTART_MILLIS)
        f.platform.listener.onResult(dictationWords(5))
        f.scheduler.advanceBy(RESTART_MILLIS)

        repeat(4) {
            f.platform.listener.onError(ConversationDictationFailure.Unknown)
            f.scheduler.advanceBy(RESTART_MILLIS)
        }

        val failed = f.controller.state as ConversationDictationState.Failed
        assertEquals(dictationWords(40), failed.retainedTranscript)
        assertTrue(f.platform.audioBuffer!!.hasPending)
        assertTrue(f.controller.canRetryRetainedAudio)
    }

    /** Discard keeps first-pass words that a longer early piece did not hear. */
    @Test
    fun discardingAfterALaterPieceFailsKeepsTheFirstPassWords() {
        val f = recording(dictationSpeech(60))
        val firstPass = dictationWords(5, 65)
        f.platform.tracksCallerAudioDisposal = true
        f.controller.paste()
        f.platform.listener.onResult(firstPass)
        answerPieces(f, dictationWords(35), null, null, null)

        val both = dictationWords(35) + " " + firstPass
        assertEquals(both, assertKeptForRetry(f).retainedTranscript)
        f.controller.discardComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))

        assertDelivered(f, both)
    }

    /** When a chat disappears, even words already released from the buffer remain readable. */
    @Test
    fun removingTheChatKeepsWordsFromBothHearings() {
        val f = recording(dictationSpeech(60))
        val firstPass = dictationWords(5, 65)
        val recovered = dictationWords(35)
        f.platform.tracksCallerAudioDisposal = true
        f.controller.send()
        f.platform.listener.onResult(firstPass)
        answerPieces(f, recovered)

        f.controller.onTargetRemoved(ACCOUNT, GROUP)

        val failed = f.controller.state as ConversationDictationState.Failed
        assertEquals("$recovered $firstPass", failed.retainedTranscript)
        assertFalse(f.platform.audioBuffer!!.hasPending)
    }

    /** A provider that answers a piece before it read all of it leaves the audio, and the first transcript stays. */
    @Test
    fun aPieceAnsweredTooEarlyKeepsTheFirstTranscript() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()
        f.platform.listener.onResult(dictationWords(40))
        answerPieces(f, dictationWords(5))
        f.scheduler.advanceBy(RESTART_MILLIS)
        f.platform.session.callerAudioFeedComplete = false
        f.platform.listener.onResult("early")

        val failed = f.controller.state as ConversationDictationState.Failed
        assertEquals(dictationWords(40), failed.retainedTranscript)
        assertTrue(f.platform.audioBuffer!!.hasPending)
    }

    /** One unreadable part can cost the provider every word of a request, but not those of its other pieces. */
    @Test
    fun aMinuteOfSpeechWithoutAnyWordIsHeardAgain() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()

        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        answerPieces(f, dictationWords(35), dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
    }

    /** Quiet speech can still produce words on a piece's third attempt while more speech is being recorded. */
    @Test
    fun quietSpeechCanBeHeardOnTheThirdAttempt() {
        val f = recording(dictationSpeech(60, voice = 500, room = 40))

        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        assertTrue(f.platform.audioBuffer!!.hasPending)
        capture(f, dictationSpeech(10))
        answerPieces(f, dictationWords(35), null, null, dictationWords(35, 35), dictationWords(35, 70))
        hearTheRest(f, dictationWords(15, 105))

        assertDelivered(f, dictationWords(120))
    }

    /** The pieces have more letters here, but the words of the one that failed are only in the first transcript. */
    @Test
    fun wordsThatOnlyTheFirstTranscriptHasSurviveABlankPiece() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()

        f.platform.listener.onResult(dictationWords(5))
        answerPieces(f, null, null, null, dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(5) + " " + dictationWords(70, 35))
    }

    /** A later piece can move the anchor for a gap that looked covered before all results arrived. */
    @Test
    fun aLaterPieceThatMovesTheGapAnchorKeepsBothReadingsAndWaitsForRetry() {
        val f = recording(dictationSpeech(60))
        val firstPass = dictationWords(26)
        val early = dictationWords(8) + " " + dictationWords(7, 11)
        val later = dictationWords(10, 8) + " " + dictationWords(4, 22)
        val originalWithGap = checkNotNull(fillConversationDictationGaps(firstPass, listOf(early), setOf(1), true))
        assertTrue(conversationDictationKeepsWords(originalWithGap, dictationWords(4, 18)))
        assertNull(fillConversationDictationGaps(firstPass, listOf(early, later), setOf(1)))
        f.controller.paste()
        f.platform.listener.onResult(firstPass)

        answerPieces(f, early, null, null, null, later)

        val recovered = checkNotNull(assertKeptForRetry(f).retainedTranscript)
        assertTrue(conversationDictationKeepsWords(recovered, firstPass))
        assertTrue(conversationDictationKeepsWords(recovered, "$early $later"))
        assertEquals(recovered, f.drafts.getValue(key()).text)
    }

    /** A later match can use all of the first transcript and leave an earlier gap without words. */
    @Test
    fun anEmptyOpeningGapKeepsTheWordsFromBothHearingsAndWaitsForRetry() {
        for (mode in ConversationDictationDeliveryMode.entries) {
            val f = recording(dictationSpeech(60))
            val shared = "start the morning meeting right now"
            val firstPass = "$shared before lunch"
            val secondPiece = "$shared with the revised agenda"
            val lastPiece = "bring the printed copies for the whole team"
            finish(f, mode)
            f.platform.listener.onResult(firstPass)
            f.scheduler.advanceBy(RESTART_MILLIS)
            val opening = checkNotNull(f.platform.session.callerAudioRequest()).chunk
            val openingPcm = opening.pcm.copyOf()

            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            answerPieces(f, null, null, secondPiece, lastPiece)

            val recovered = checkNotNull(assertKeptForRetry(f).retainedTranscript)
            assertTrue(conversationDictationKeepsWords(recovered, firstPass))
            assertTrue(conversationDictationKeepsWords(recovered, "$secondPiece $lastPiece"))
            assertEquals(recovered, f.drafts.getValue(key()).text)

            f.controller.retry()
            f.scheduler.advanceBy(RESTART_MILLIS)
            val retried = checkNotNull(f.platform.session.callerAudioRequest()).chunk
            assertEquals(opening.chunkId, retried.chunkId)
            assertArrayEquals(openingPcm, retried.pcm)

            val openingText = "Check that the sound is on."
            f.platform.listener.onResult(openingText)
            assertDelivered(f, "$openingText $recovered")
        }
    }

    /** A later piece already accounts for the lone recognized word, so the opening still needs Retry. */
    @Test
    fun aSharedSingleWordCannotCoverAnOpeningPiece() {
        for (mode in ConversationDictationDeliveryMode.entries) {
            val f = recording(dictationSpeech(60))
            finish(f, mode)
            f.platform.listener.onResult("Yes.")
            f.scheduler.advanceBy(RESTART_MILLIS)
            val opening = checkNotNull(f.platform.session.callerAudioRequest()).chunk
            val openingPcm = opening.pcm.copyOf()

            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            answerPieces(f, null, null, "yes", "We should order another box.")

            val recovered = checkNotNull(assertKeptForRetry(f).retainedTranscript)
            assertTrue(conversationDictationKeepsWords(recovered, "yes We should order another box."))
            f.controller.retry()
            f.scheduler.advanceBy(RESTART_MILLIS)
            val retried = checkNotNull(f.platform.session.callerAudioRequest()).chunk
            assertEquals(opening.chunkId, retried.chunkId)
            assertArrayEquals(openingPcm, retried.pcm)
        }
    }

    /** The first transcript stopped inside the first piece, so nothing else has the words of the second. */
    @Test
    fun aSpokenPieceWithoutWordsIsTriedAgainAfterTheFirstTranscriptHadSome() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()

        f.platform.listener.onResult(dictationWords(5))
        answerPieces(f, dictationWords(35), null, dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
    }

    /** The words in the middle are only in the first transcript, and the end only in the pieces. */
    @Test
    fun wordsBetweenTwoPiecesComeFromTheFirstTranscript() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()

        f.platform.listener.onResult(dictationWords(50))
        answerPieces(f, dictationWords(35), null, null, null, dictationWords(35, 70))

        assertDelivered(f, dictationWords(50) + " " + dictationWords(35, 70))
    }

    /** The first transcript ended long before the piece without words, so only its audio still has them. */
    @Test
    fun aPieceThatTheFirstTranscriptNeverReachedWaitsForRetry() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()

        f.platform.listener.onResult(dictationWords(5))
        answerPieces(f, dictationWords(35), null, null, null)

        assertEquals(dictationWords(35), assertKeptForRetry(f).retainedTranscript)
        f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
        answerPieces(f, dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
    }

    /** The first transcript ended exactly with the first piece, so it has no word for the second one. */
    @Test
    fun aPieceBehindTheEndOfTheFirstTranscriptWaitsForRetry() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()

        f.platform.listener.onResult(dictationWords(35))
        answerPieces(f, dictationWords(35), null, null, null)

        assertEquals(dictationWords(35), assertKeptForRetry(f).retainedTranscript)
        f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
        answerPieces(f, dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
    }

    /** The words behind the first piece can all belong to the second one, so the third one waits. */
    @Test
    fun theSecondOfTwoPiecesWithoutWordsWaitsForRetry() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()

        f.platform.listener.onResult(dictationWords(50))
        answerPieces(f, dictationWords(35), null, null, null, null, null, null)

        assertEquals(dictationWords(50), assertKeptForRetry(f).retainedTranscript)
    }

    /** Without a shared passage before the piece, nobody knows which words of the first transcript belong there. */
    @Test
    fun aPieceWhosePlaceIsUnknownWaitsForRetry() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()

        f.platform.listener.onResult(dictationWords(50))
        answerPieces(f, dictationWords(35, 500), null, null, null)

        val both = dictationWords(35, 500) + " " + dictationWords(50)
        assertEquals(both, assertKeptForRetry(f).retainedTranscript)
    }

    /** The recording stops while the microphone is open. Every accepted text and all audio not yet heard survive. */
    @Test
    fun aPieceThatWaitsForRetryKeepsWhatWasRecordedSoFar() {
        val f = recording(dictationSpeech(60))
        f.platform.listener.onResult(dictationWords(105))
        capture(f, dictationSpeech(60))
        answerPieces(f, dictationWords(5, 105))
        capture(f, dictationSpeech(10))

        answerPieces(f, dictationWords(35, 105), null, null, null)

        val texts = assertKeptForRetry(f).retainedTranscript
        assertEquals(dictationWords(140), texts)
        assertFalse(f.controller.captureInProgress)
        f.platform.audioBuffer!!.finish()
        f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
        answerPieces(f, dictationWords(35, 140), dictationWords(35, 175), dictationWords(15, 210))

        assertDelivered(f, dictationWords(225))
    }

    /** A sub-threshold but varying first piece gets another attempt after Paste. */
    @Test
    fun veryQuietSpeechInTheFirstPieceGetsAnotherAttempt() {
        val f = recording(dictationSpeech(20, voice = 26, room = 7) + dictationSpeech(40))
        f.controller.paste()
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)

        answerPieces(f, null, dictationWords(35), dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
    }

    /** A blank answer on a very quiet middle piece keeps another attempt after louder speech. */
    @Test
    fun veryQuietSpeechAfterLouderSpeechGetsAnotherAttempt() {
        val f = recording(dictationSpeech(18) + dictationSpeech(24, voice = 26, room = 7) + dictationSpeech(18))
        f.controller.paste()
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)

        answerPieces(f, dictationWords(35), null, dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
    }

    /** The quiet passage spans both cut windows so its peak stays below the live-speech threshold. */
    @Test
    fun veryQuietSpeechInALiveMiddlePieceStaysAvailableAfterThreeBlanks() {
        val f = recording(dictationSpeech(16) + dictationSpeech(28, voice = 500) + dictationSpeech(16))
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        answerPieces(f, dictationWords(35))

        f.scheduler.advanceBy(RESTART_MILLIS)
        val piece = checkNotNull(f.platform.session.callerAudioRequest()).chunk
        assertTrue(f.controller.captureInProgress)
        assertTrue(conversationDictationPcm16Peak(piece.pcm) < CALLER_AUDIO_SPEECH_PEAK)
        assertFalse(piece.isSteadyNoise())
        assertTrue(checkNotNull(conversationDictationVoice(piece.pcm)).saysMoreThan(""))
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        repeat(2) {
            f.scheduler.advanceBy(RESTART_MILLIS)
            val retry = checkNotNull(f.platform.session.callerAudioRequest()).chunk
            assertEquals(piece.chunkId, retry.chunkId)
            assertArrayEquals(piece.pcm, retry.pcm)
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        }

        assertEquals(dictationWords(35), assertKeptForRetry(f).retainedTranscript)
        assertFalse(f.controller.captureInProgress)
        f.platform.audioBuffer!!.finish()
        f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
        answerPieces(f, dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
    }

    /** Both levels in the final piece are room tone, even when the cut starts at the earliest pause. */
    @Test
    fun aQuietRoomChangeInALivePieceStillLetsRecordingContinue() {
        val roomChange = dictationPcm(List(260) { if (it < 110) ROOM_AMPLITUDE else 315 })
        val f = recording(dictationSpeech(34) + roomChange)
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        answerPieces(f, dictationWords(35), dictationWords(35, 35))

        f.scheduler.advanceBy(RESTART_MILLIS)
        val roomPiece = checkNotNull(f.platform.session.callerAudioRequest()).chunk
        assertFalse(roomPiece.isSteadyNoise())
        assertTrue(conversationDictationIsSteadyNoiseChange(roomPiece.pcm))
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        answerPieces(f, null, null)

        assertTrue(f.controller.captureInProgress)
        assertFalse(f.platform.audioBuffer!!.hasPending)
        capture(f, dictationSpeech(10))
        hearTheRest(f, dictationWords(15, 70))

        assertDelivered(f, dictationWords(85))
    }

    /** A brief sound in an otherwise quiet pause may be a word, so Retry keeps that audio. */
    @Test
    fun aFaintSoundInALivePauseStaysAvailableAfterThreeBlanks() {
        val pause = dictationPcm(List(260) { if (it in 140..141) 200 else ROOM_AMPLITUDE })
        val f = recording(dictationSpeech(34) + pause)
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        answerPieces(f, dictationWords(35), dictationWords(35, 35))

        f.scheduler.advanceBy(RESTART_MILLIS)
        val piece = checkNotNull(f.platform.session.callerAudioRequest()).chunk
        assertTrue(conversationDictationPcm16Peak(piece.pcm) < CALLER_AUDIO_SPEECH_PEAK)
        assertFalse(piece.isSteadyNoise())
        assertFalse(conversationDictationIsSteadyNoiseChange(piece.pcm))
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        answerPieces(f, null, null)

        assertEquals(dictationWords(70), assertKeptForRetry(f).retainedTranscript)
        assertFalse(f.controller.captureInProgress)
    }

    /** A released silent piece cannot anchor first-pass words before an unheard voice. */
    @Test
    fun aBlankSpokenPieceAfterASilentPieceWaitsForRetry() {
        val f = recording(dictationPcm(List(200) { ROOM_AMPLITUDE }) + dictationSpeech(40))
        val laterWords = dictationWords(5, 70)
        f.controller.paste()
        f.platform.listener.onResult(laterWords)

        answerPieces(f, null, null, null, null)

        assertEquals(laterWords, assertKeptForRetry(f).retainedTranscript)
    }

    /** Starting a second hearing must leave the piece its full retry budget while capture is open. */
    @Test
    fun automaticFinishLetsAnAudiblePieceUseItsThirdAttempt() {
        val f = recording(dictationSpeech(60), finishAfterSilenceMillis = 3_000L)
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)

        answerPieces(f, null, null, dictationWords(35), dictationWords(35, 35), dictationWords(35, 70))
        assertTrue(f.controller.captureInProgress)
        f.controller.paste()

        assertDelivered(f, dictationWords(105))
    }

    /** Someone talks over a fan, not much louder than it. That is no proof of silence, so the audio stays. */
    @Test
    fun aPieceWithSpeechOverAFanIsNotTakenForTheFan() {
        val quieter = dictationSpeech(44, voice = 2_800, room = FAN)
        val f = recording(dictationSpeech(16, voice = 6_000, room = FAN) + quieter)
        f.controller.paste()

        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        answerPieces(f, dictationWords(20), null, null, null)

        assertEquals(dictationWords(20), assertKeptForRetry(f).retainedTranscript)
    }

    /** A 40 ms word crosses two frames and only the short windows exceed the room-noise threshold. */
    @Test
    fun aShortWordAcrossTwoFramesIsNotTakenForTheFan() {
        val fan = dictationPcm(List(440) { FAN })
        val word = dictationPcm(listOf(2_700))
        val frame = DICTATION_LEVEL_FRAME_BYTES
        word.copyInto(fan, 200 * frame - frame / 5, endIndex = frame * 2 / 5)
        val f = recording(dictationSpeech(16, voice = 6_000, room = FAN) + fan)
        f.controller.paste()

        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        answerPieces(f, dictationWords(20), null, null, null)

        assertEquals(dictationWords(20), assertKeptForRetry(f).retainedTranscript)
    }

    /** While the microphone stays open, a steady fan can settle before any piece runs out of attempts. */
    @Test
    fun aSteadyFanGoesAtOnceWhileTheMicrophoneStaysOpen() {
        val f = recording(dictationSpeech(16, voice = 6_000, room = FAN) + dictationPcm(List(440) { FAN }))

        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        answerPieces(f, dictationWords(20), null, null)
        assertTrue(f.controller.captureInProgress)
        finish(f)

        assertDelivered(f, dictationWords(20))
    }

    /** A short final microphone read can contain speech even when every whole reading is fan noise. */
    @Test
    fun anAudiblePartialFrameAtTheEndOfAPieceSurvivesItsFirstBlank() {
        val fan = dictationPcm(List(240) { FAN })
        val tail = dictationPcm(listOf(2_700)).copyOf(DICTATION_LEVEL_FRAME_BYTES / 5)
        val f = recording(dictationSpeech(16, voice = 8_000, room = FAN) + fan + tail)
        f.controller.paste()
        f.platform.listener.onResult(dictationWords(5))

        answerPieces(f, dictationWords(20))
        f.scheduler.advanceBy(RESTART_MILLIS)
        val lastPiece = checkNotNull(f.platform.session.callerAudioRequest()).chunk
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        f.scheduler.advanceBy(RESTART_MILLIS)

        assertTrue(f.platform.audioBuffer!!.hasPending)
        val retried = checkNotNull(f.platform.session.callerAudioRequest()).chunk
        assertEquals(lastPiece.chunkId, retried.chunkId)
    }

    /** Continuous speech at the prospective boundary cannot drop a word the first pass captured. */
    @Test
    fun withoutAPauseAThinTranscriptKeepsItsBoundaryWord() {
        val amplitudes = List(400) { if (it < 90) ROOM_AMPLITUDE else SPEECH_AMPLITUDE }
        assertBoundaryWordKept(amplitudes)
    }

    @Test
    fun aBriefDropInVolumeKeepsTheBoundaryWord() =
        assertBoundaryWordKept(
            List(400) {
                when {
                    it < 90 -> ROOM_AMPLITUDE
                    it in 199..201 -> 1_900
                    else -> SPEECH_AMPLITUDE
                }
            },
        )

    @Test
    fun aLongerDropInVolumeKeepsTheBoundaryWord() = assertBoundaryWordKept(speechWithSofterBoundary(1_900))

    @Test
    fun aSplitUsingTheLocalBackgroundKeepsTheBoundaryWord() {
        val f = recording(dictationPcm(speechWithSofterBoundary(1_000)))
        f.controller.paste()
        f.platform.listener.onResult("Keep the password near the console.")

        answerPieces(f, "Keep the", "near the console. Write down what happens next.")

        assertDelivered(f, "Keep the password near the console. Write down what happens next.")
    }

    /** A gap filled from the first hearing must not replace a different word heard after the cut. */
    @Test
    fun fillingAGapAtANearbyCutKeepsTheWordsFromBothHearings() {
        val f = recording(dictationPcm(speechWithSofterBoundary(1_000)))
        val shared = "see the bright light over the old desk"
        val firstTail = "after you finish work"
        f.controller.paste()
        f.platform.listener.onResult("Get ready to $shared $firstTail")

        answerPieces(f, null, null, null, "$shared tonight")

        assertDelivered(f, "Get ready to $shared tonight $firstTail")
    }

    private fun assertBoundaryWordKept(amplitudes: List<Int>) {
        val text = "Keep the password near the console."
        val f = recording(dictationPcm(amplitudes))
        f.controller.paste()

        f.platform.listener.onResult(text)

        assertDelivered(f, text)
        assertEquals(1, f.platform.sessions.size)
    }

    /** Someone turns away and speaks far more quietly. That voice gets every attempt, like any other. */
    @Test
    fun aMuchQuieterPieceIsTriedAgainAfterAMinuteWithoutWords() {
        val f = recording(dictationSpeech(40) + dictationSpeech(20, voice = 262, room = 20))
        f.controller.paste()

        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        answerPieces(f, dictationWords(35), dictationWords(35, 35), null, dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
    }

    /** Punctuation is no first transcript that could stand for a piece. */
    @Test
    fun aFirstResultOfOnlyPunctuationDoesNotLetASpokenPieceGo() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()

        f.platform.listener.onResult("...")
        answerPieces(f, null, null, null)

        assertEquals("", assertKeptForRetry(f).retainedTranscript.orEmpty())
        f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
        answerPieces(f, dictationWords(35), dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
    }

    /** A piece with a voice in it that returns only punctuation has not been heard. */
    @Test
    fun aPieceOfOnlyPunctuationIsTriedAgain() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()

        f.platform.listener.onResult("w100000 w100001")
        answerPieces(f, dictationWords(35), "...", dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
    }

    /** In a short dictation the punctuation can be all that was said. */
    @Test
    fun aShortDictationOfOnlyPunctuationIsAccepted() {
        val f = recording(dictationSpeech(2))
        f.controller.paste()

        f.platform.listener.onResult("?")

        assertDelivered(f, "?")
    }

    /** One short word in a long pause is still a voice, so its piece gets every attempt. */
    @Test
    fun aPieceWithOneShortWordIsTriedAgain() {
        val pause = List(300) { if (it in 200..202) SPEECH_AMPLITUDE else ROOM_AMPLITUDE }
        val f = recording(dictationSpeech(30) + dictationPcm(pause))
        f.controller.paste()

        f.platform.listener.onResult(dictationWords(5))
        answerPieces(f, dictationWords(35), dictationWords(15, 35), null, "w100050")

        assertDelivered(f, dictationWords(51))
    }

    /** Retry goes on with the piece that failed, and the text before it is neither lost nor written twice. */
    @Test
    fun retryAfterAFailedPieceContinuesWithThatPiece() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()
        f.platform.listener.onResult(dictationWords(40))
        answerPieces(f, dictationWords(35))
        repeat(4) {
            f.scheduler.advanceBy(RESTART_MILLIS)
            f.platform.listener.onError(ConversationDictationFailure.Unknown)
        }
        assertTrue(f.controller.canRetryRetainedAudio)

        f.controller.retry()
        answerPieces(f, dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
    }

    /** The place of a piece without words is still known when a later piece fails and Retry goes on. */
    @Test
    fun retryStillFillsThePlaceOfAnEarlierPiece() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()
        f.platform.listener.onResult(dictationWords(40))
        answerPieces(f, null, null, null, dictationWords(35, 35))
        repeat(4) {
            f.scheduler.advanceBy(RESTART_MILLIS)
            f.platform.listener.onError(ConversationDictationFailure.Unknown)
        }
        assertTrue(f.controller.canRetryRetainedAudio)

        f.controller.retry()
        answerPieces(f, dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
    }

    @Test
    fun anUnfinishedSecondHearingKeepsTheFilledFirstPieceInOrder() {
        val f = recording(dictationSpeech(60))
        val first = "The early sentence belongs before the rest."
        val second = "A later thought is entirely different."
        val third = "Finally we reach the conclusion."
        f.controller.paste()
        f.platform.listener.onResult(first)
        answerPieces(f, null, null, null, second)
        repeat(4) {
            f.scheduler.advanceBy(RESTART_MILLIS)
            f.platform.listener.onError(ConversationDictationFailure.Unknown)
        }

        assertEquals("$first $second", assertKeptForRetry(f).retainedTranscript)
        assertEquals("$first $second", f.drafts.getValue(key()).text)
        f.controller.retry()
        answerPieces(f, third)

        assertDelivered(f, "$first $second $third")
    }

    /** Another attempt at a piece must not glue the pieces together to the request that already failed. */
    @Test
    fun aPieceWithoutWordsIsTriedAgainWithinItsOwnLimits() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()

        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        answerPieces(f, null, dictationWords(35), dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
        assertEquals(0, f.platform.sessions.sumOf { it.retriedCallerAudioWithFollowingAudio })
    }

    /** The first result took most of the time after Paste, which must not run out during the second hearing. */
    @Test
    fun theSecondHearingGetsItsOwnTime() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()

        f.scheduler.advanceBy(SLOW_ANSWER_MILLIS)
        f.platform.listener.onResult("w100000 w100001")
        f.scheduler.advanceBy(RESTART_MILLIS)
        f.platform.listener.onReady()
        f.scheduler.advanceBy(SLOW_ANSWER_MILLIS)
        f.platform.listener.onResult(dictationWords(35))
        answerPieces(f, dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
    }

    /** The extra time is given once for each request, so a speech app that stops answering still ends in Retry. */
    @Test
    fun aHungPieceStillTimesOut() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()
        f.platform.listener.onResult(dictationWords(40))
        f.scheduler.advanceBy(RESTART_MILLIS)
        f.platform.listener.onReady()

        f.scheduler.advanceBy(ConversationDictationController.CALLER_AUDIO_DRAIN_TIMEOUT_MILLIS)

        val failed = f.controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.TimedOut, failed.reason)
        assertEquals(dictationWords(40), failed.retainedTranscript)
        assertTrue(f.controller.canRetryRetainedAudio)
    }

    /** Each waiting request can need a second hearing, and a hung last piece still keeps every word and its audio. */
    @Test
    fun twoRequestsAreBothHeardAgainAfterPaste() {
        val f = recording(dictationSpeech(60))
        capture(f, dictationSpeech(24))
        f.platform.audioBuffer!!.finish()
        f.controller.paste()

        f.platform.listener.onResult("w100000 w100001")
        answerPieces(f, dictationWords(35), dictationWords(35, 35), dictationWords(35, 70), "w100105 w100106")
        answerPieces(f, dictationWords(20, 105))
        f.scheduler.advanceBy(RESTART_MILLIS)
        f.platform.listener.onReady()
        f.scheduler.advanceBy(ConversationDictationController.CALLER_AUDIO_DRAIN_TIMEOUT_MILLIS)

        val failed = f.controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.TimedOut, failed.reason)
        assertTrue(failed.retainedTranscript.orEmpty().startsWith(dictationWords(125)))
        assertTrue(f.controller.canRetryRetainedAudio)
    }

    /** A complete transcript is accepted at once, so ordinary dictation costs no second request. */
    @Test
    fun aCompleteTranscriptIsAcceptedAtOnce() {
        val f = recording(dictationSpeech(60))
        f.controller.paste()

        f.platform.listener.onResult(dictationWords(100))

        assertDelivered(f, dictationWords(100))
        assertEquals(1, f.platform.sessions.size)
    }

    private companion object {
        const val SLOW_ANSWER_MILLIS = 60_000L

        /** Peak 0.046 of full scale, louder than the level the recorder counts as speech. */
        const val FAN = 1_500
    }
}
