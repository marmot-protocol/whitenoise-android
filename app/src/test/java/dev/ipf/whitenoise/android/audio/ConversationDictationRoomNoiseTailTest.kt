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
 * Someone stops talking and looks for the button. The room in that pause has no words, so it must not end a complete
 * dictation with an error. Anything louder than that room may be a word nobody recognized, and keeps its audio.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationRoomNoiseTailTest : ConversationDictationRecordedAudioHarness() {
    /** The pause is in the same request as the words, and says nothing about how much text they should give. */
    @Test
    fun tenSecondsOfPauseInOneRequestCostNothing() =
        withPasteAndSend { mode ->
            val f = recording(dictationSpeech(20) + room(10))
            finish(f, mode)

            f.platform.listener.onResult(dictationWords(35))

            assertDelivered(f, dictationWords(35), mode)
            assertEquals(1, f.platform.sessions.size)
        }

    @Test
    fun varyingNoiseInOneRequestKeepsTheTranscriptAndAudioForRetry() =
        withPasteAndSend { mode ->
            val noise = dictationPcm(List(140) { if (it % 2 == 0) 2_200 else 300 })
            val f = recording(dictationSpeech(12) + room(2) + noise)
            val text =
                "We met at the station this morning and brought the blue bag with us on the train before leaving for home."
            finish(f, mode)

            f.platform.listener.onResult(text)
            answerPieces(f, text)
            untilItEnds(f) { f.platform.listener.onError(ConversationDictationFailure.NoMatch) }

            assertEquals(text, assertKeptForRetry(f).retainedTranscript)
            assertEquals(text, f.drafts.getValue(key()).text)
        }

    /** The reported failure: the last request holds only the room, and every word is there already. */
    @Test
    fun tenSecondsOfPauseAfterALongRequestEndWithoutAnError() =
        withPasteAndSend { mode ->
            val f = longRequestThen(room(10), mode)

            f.platform.listener.onError(ConversationDictationFailure.NoMatch)

            assertDelivered(f, dictationWords(80), mode)
            assertEquals("the pause is asked about once", 2, f.platform.sessions.size)
        }

    /** The same pause behind several requests that all still wait for their answer. */
    @Test
    fun tenSecondsOfPauseBehindSeveralWaitingRequestsEndWithoutAnError() =
        withPasteAndSend { mode ->
            val f = recording(dictationSpeech(60))
            capture(f, dictationSpeech(60))
            capture(f, dictationSpeech(60))
            capture(f, room(10))
            finish(f, mode)

            f.platform.listener.onResult(dictationWords(90))
            answerPieces(f, dictationWords(90, 90), dictationWords(90, 180), null)

            assertDelivered(f, dictationWords(270), mode)
        }

    /** A long pause for thought fills a whole request between two that have words. */
    @Test
    fun aRequestOfRoomNoiseBetweenTwoSpokenOnesEndsWithoutAnError() =
        withPasteAndSend { mode ->
            val f = recording(dictationSpeech(60))
            capture(f, room(60))
            capture(f, dictationSpeech(20))
            finish(f, mode)

            f.platform.listener.onResult(dictationWords(90))
            answerPieces(f, null, dictationWords(30, 90))

            assertDelivered(f, dictationWords(120), mode)
        }

    /** Some speech apps report the pause as an empty text instead of an error. */
    @Test
    fun anEmptyTextForThePauseIsTheSameAnswer() =
        withPasteAndSend { mode ->
            val f = longRequestThen(room(10), mode)

            f.platform.listener.onResult("")

            assertDelivered(f, dictationWords(80), mode)
        }

    /** A final piece of digital silence completes the second hearing even if the provider answered it early. */
    @Test
    fun silentFinalPieceKeepsTheLongerCorrectedTranscript() =
        withPasteAndSend { mode ->
            val f = recording(dictationSpeech(18) + dictationPcm(List(220) { 0 }))
            finish(f, mode)
            f.platform.listener.onResult("I'll meet")
            val corrected = "I will meet you at the station tomorrow."
            answerPieces(f, corrected)

            f.scheduler.advanceBy(RESTART_MILLIS)
            val tail = checkNotNull(f.platform.session.callerAudioRequest()).chunk
            assertFalse(tail.hasSpeech)
            assertTrue(checkNotNull(f.platform.audioBuffer).isFinalChunk(tail.chunkId))
            f.platform.session.callerAudioHasSpeech = tail.hasSpeech
            f.platform.session.callerAudioFinalChunk = true
            f.platform.session.callerAudioFeedComplete = false
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)

            assertDelivered(f, corrected, mode)
        }

    /** A speech app that needs the words before a pause gets them once before the pause goes. */
    @Test
    fun thePauseIsHeardOnceMoreWithTheWordsBeforeItWhereTheyAreAtHand() =
        withPasteAndSend { mode ->
            val f = recording(dictationSpeech(12), anchoredBuffer())
            capture(f, room(10))
            finish(f, mode)
            f.platform.listener.onResult(dictationWords(18))
            answerPieces(f, null)
            assertFalse(f.controller.state is ConversationDictationState.Idle)
            f.scheduler.advanceBy(RESTART_MILLIS)
            assertEquals(22, seconds(f))

            answerPieces(f, null)

            assertDelivered(f, dictationWords(18), mode)
            assertEquals(3, f.platform.sessions.size)
        }

    @Test
    fun aBlankAnchoredRequestCanRecoverWordsWithThePreviousSpan() =
        withPasteAndSend { mode ->
            val f = recording(dictationSpeech(12), anchoredBuffer())
            capture(f, dictationSpeech(15))
            finish(f, mode)
            f.platform.listener.onResult(dictationWords(18))

            answerPieces(f, null)
            f.scheduler.advanceBy(RESTART_MILLIS)
            assertEquals(27, seconds(f))
            val replay = checkNotNull(f.platform.session.callerAudioRequest())
            assertTrue(replay.replacedSpanId != null)
            f.platform.listener.onResult(dictationWords(34))

            assertDelivered(f, dictationWords(34), mode)
        }

    @Test
    fun aQuietBlankAnchoredRequestLetsTheOpenRecordingContinueAfterReplay() {
        val f = recording(dictationSpeech(12), anchoredBuffer())
        capture(f, dictationSpeech(15, voice = 500, room = ROOM))
        f.platform.listener.onResult(dictationWords(18))

        answerPieces(f, null, null)

        assertTrue(f.controller.captureInProgress)
        assertFalse(f.platform.audioBuffer!!.hasPending)
        capture(f, dictationSpeech(15))
        hearTheRest(f, dictationWords(20, 18))
        assertDelivered(f, dictationWords(38))
    }

    /** An unchanged replay of one pause must leave the preceding spoken audio as the reference for the next. */
    @Test
    fun anUnchangedReplayKeepsTheVoiceReferenceForTheNextPause() {
        val f = recording(dictationSpeech(12), anchoredBuffer())
        capture(f, dictationPcm(List(100) { if (it % 2 == 0) 160 else 40 }))
        assertTrue(f.platform.audioBuffer!!.sealCurrentIfAtLeast(2))
        capture(f, room(10))
        finish(f, ConversationDictationDeliveryMode.SendOnFinish)
        val words = dictationWords(18)
        f.platform.listener.onResult(words)

        answerPieces(f, null, words, null, null)

        assertDelivered(f, words, ConversationDictationDeliveryMode.SendOnFinish)
    }

    @Test
    fun punctuationOnAReplayKeepsTheVoiceReferenceForTheNextPause() {
        val f = recording(dictationSpeech(12), anchoredBuffer())
        capture(f, dictationPcm(List(100) { if (it % 2 == 0) 160 else 40 }))
        assertTrue(f.platform.audioBuffer!!.sealCurrentIfAtLeast(2))
        capture(f, room(10))
        finish(f, ConversationDictationDeliveryMode.SendOnFinish)
        val words = dictationWords(18)
        f.platform.listener.onResult(words)

        answerPieces(f, null, "$words.", null, null)

        assertDelivered(f, "$words.", ConversationDictationDeliveryMode.SendOnFinish)
    }

    @Test
    fun aCorrectedReplayKeepsTheVoiceReferenceForTheNextPause() = assertCorrectionKeepsVoiceReference("newword")

    @Test
    fun aSplitWordReplayKeepsTheVoiceReferenceForTheNextPause() = assertCorrectionKeepsVoiceReference("book shop")

    private fun assertCorrectionKeepsVoiceReference(
        correction: String,
        original: String = "bookshop",
    ) = withPasteAndSend { mode ->
        val f = recording(dictationSpeech(12), anchoredBuffer())
        capture(f, room(10))
        assertTrue(f.platform.audioBuffer!!.sealCurrentIfAtLeast(2))
        capture(f, room(10))
        finish(f, mode)
        val words = dictationWords(18).replace("w100007", original)
        val corrected = words.replace(original, correction)
        f.platform.listener.onResult(words)
        answerPieces(f, null)
        f.scheduler.advanceBy(RESTART_MILLIS)
        val replay = checkNotNull(f.platform.session.callerAudioRequest())
        assertTrue(replay.replacedSpanId != null)

        f.platform.listener.onResult(corrected)
        answerPieces(f, null, null)

        assertDelivered(f, corrected, mode)
    }

    /** The second look covers the words before the pause too, so a lone question mark must not replace them. */
    @Test
    fun punctuationFromTheSecondLookDoesNotReplaceTheWords() =
        withPasteAndSend { mode ->
            val f = recording(dictationSpeech(12), anchoredBuffer())
            capture(f, room(10))
            finish(f, mode)
            f.platform.listener.onResult(dictationWords(18))

            answerPieces(f, null, "?")

            assertDelivered(f, dictationWords(18), mode)
        }

    /** A short punctuation-only answer can gain an emoji from the next part of the recording. */
    @Test
    fun aPunctuationOnlyAnchorCanGainAnEmojiFromTheSecondLook() =
        withPasteAndSend { mode ->
            val f = recording(dictationSpeech(10), anchoredBuffer())
            capture(f, room(10))
            finish(f, mode)
            f.platform.listener.onResult("?")
            answerPieces(f, null)

            f.scheduler.advanceBy(RESTART_MILLIS)
            val replay = f.platform.session.callerAudioRequest()
            assertTrue(replay?.replacedSpanId != null)
            f.platform.listener.onResult("? \uD83D\uDE0A")

            assertDelivered(f, "? \uD83D\uDE0A", mode)
        }

    @Test
    fun punctuationCannotSettleReplayWithEightSecondsOfVoiceAcrossBothParts() =
        withPasteAndSend { mode ->
            val f = recording(dictationSpeech(10), anchoredBuffer())
            capture(f, dictationSpeech(10))
            finish(f, mode)
            f.platform.listener.onResult("?")
            answerPieces(f, null)
            f.scheduler.advanceBy(RESTART_MILLIS)
            assertEquals(20, seconds(f))

            f.platform.listener.onResult("?")

            assertTrue(f.platform.audioBuffer!!.hasPending)
            answerPieces(f, dictationWords(24))
            assertDelivered(f, dictationWords(24), mode)
        }

    /** Speech can be steady on its own and still stand out against the room in a replay's anchor. */
    @Test
    fun punctuationCannotSettleReplayWithSustainedVoiceAboveTheAnchorRoom() =
        assertPunctuationReplayKeepsSpeech(
            room(10),
            anchorVoiceFrames = 0,
        )

    /** The anchor can contain speech as well as a sample of the room. */
    @Test
    fun punctuationCannotSettleReplayWhenTheAnchorAlsoContainsVoice() =
        assertPunctuationReplayKeepsSpeech(
            room(3) + denseSpeech(70),
            anchorVoiceFrames = 70,
        )

    private fun denseSpeech(frames: Int): ByteArray = dictationPcm(List(frames) { if (it % 2 == 0) 3_600 else 4_200 })

    private fun assertPunctuationReplayKeepsSpeech(
        anchor: ByteArray,
        anchorVoiceFrames: Int,
    ) = withPasteAndSend { mode ->
        val speech = denseSpeech(100)
        assertEquals(anchorVoiceFrames, conversationDictationVoice(anchor)?.frames)
        assertEquals(0, conversationDictationVoice(speech)?.frames)
        val f = recording(anchor, anchoredBuffer())
        capture(f, speech)
        finish(f, mode)
        f.platform.listener.onResult("?")
        answerPieces(f, null)
        f.scheduler.advanceBy(RESTART_MILLIS)
        assertEquals(20, seconds(f))
        val replay = f.platform.session.callerAudioRequest()
        assertTrue(replay?.replacedSpanId != null)

        f.platform.listener.onResult("?")

        assertTrue(f.platform.audioBuffer!!.hasPending)
        answerPieces(f, dictationWords(24))
        assertDelivered(f, dictationWords(24), mode)
    }

    @Test
    fun quietWordsAddedAtTheEndOfAReplayKeepTheNextUnheardWord() {
        val first = dictationWords(18)
        assertLongerQuietReplayKeepsNextWord(first, "$first speak softly now")
    }

    /** A replay can correct a word while it adds speech from the newly quiet part. */
    @Test
    fun aReplayWithACorrectionAndMoreQuietWordsKeepsTheNextUnheardWord() {
        val first = dictationWords(18)
        val corrected = first.replaceFirst("w100000", "corrected")
        assertLongerQuietReplayKeepsNextWord(first, "$corrected speak softly now")
    }

    @Test
    fun aJoinedWordAndANewWordInTheReplayKeepTheNextQuietWord() {
        val first = dictationWords(18).replaceFirst("w100000", "book shop")
        assertLongerQuietReplayKeepsNextWord(first, "${first.replaceFirst("book shop", "bookshop")} now")
    }

    @Test
    fun anAlteredJoinedWordAndANewWordKeepTheNextQuietWord() {
        val first = dictationWords(18).replaceFirst("w100000", "all right")
        assertLongerQuietReplayKeepsNextWord(first, "${first.replaceFirst("all right", "alright")} now")
    }

    @Test
    fun anAlteredJoinAloneKeepsTheVoiceReference() = assertCorrectionKeepsVoiceReference("alright", "all right")

    @Test
    fun aJoinedWordWithACorrectionStillKeepsTheNextQuietWord() {
        val first = dictationWords(18).replaceFirst("w100000", "book shop")
        val corrected = first.replaceFirst("book shop", "bookshop").replaceFirst("w100001", "corrected")
        assertLongerQuietReplayKeepsNextWord(first, "$corrected now")
    }

    private fun assertLongerQuietReplayKeepsNextWord(
        first: String,
        extended: String,
    ) = withPasteAndSend { mode ->
        val f = recording(dictationSpeech(12), anchoredBuffer())
        capture(f, dictationSpeech(12, voice = 60, room = ROOM))
        assertTrue(f.platform.audioBuffer!!.sealCurrentIfAtLeast(2))
        capture(f, room(4) + dictationPcm(List(10) { 120 }) + room(5))
        finish(f, mode)
        f.platform.listener.onResult(first)
        answerPieces(f, null)
        f.scheduler.advanceBy(RESTART_MILLIS)
        assertEquals(24, seconds(f))
        f.platform.listener.onResult(extended)
        f.scheduler.advanceBy(RESTART_MILLIS)
        assertEquals(10, seconds(f))

        untilItEnds(f) { f.platform.listener.onError(ConversationDictationFailure.NoMatch) }

        assertEquals(extended, assertKeptForRetry(f).retainedTranscript)
    }

    /** Words that only come out together with the audio before them are still found. */
    @Test
    fun aWordFoundInTheSecondLookIsKept() =
        withPasteAndSend { mode ->
            val f = recording(dictationSpeech(12), anchoredBuffer())
            capture(f, room(10))
            finish(f, mode)
            f.platform.listener.onResult(dictationWords(18))

            answerPieces(f, null, dictationWords(19))

            assertDelivered(f, dictationWords(19), mode)
        }

    /** Someone who trails off is quieter than the level the app counts as speech, but not as quiet as the room. */
    @Test
    fun aMutteredLastWordKeepsItsAudio() =
        withPasteAndSend { mode ->
            assertTailIsKept(longRequestThen(room(4) + murmur() + room(5), mode))
        }

    @Test
    fun anUnchangedReplayKeepsANewMutteredWordForRetry() =
        withPasteAndSend { mode ->
            val f = recording(dictationSpeech(12), anchoredBuffer())
            val tail = room(4) + murmur() + room(5)
            capture(f, tail)
            finish(f, mode)
            val words = dictationWords(18)
            f.platform.listener.onResult(words)

            answerPieces(f, null, words)

            assertEquals(words, assertKeptForRetry(f).retainedTranscript)
            assertTrue(f.platform.audioBuffer!!.hasPending)
        }

    @Test
    fun aClickAcrossTwoFramesLetsAnUnchangedReplaySettle() =
        withPasteAndSend { mode ->
            val f = recording(dictationSpeech(12), anchoredBuffer())
            val click = dictationPcm(listOf(DOOR)).copyOf(DICTATION_LEVEL_FRAME_BYTES / 5)
            val pause = room(9)
            val halfwayAcrossFrameEdge = 4 * PCM_BYTES_PER_SECOND - click.size / 2
            click.copyInto(pause, destinationOffset = halfwayAcrossFrameEdge)
            capture(f, pause)
            finish(f, mode)
            val words = dictationWords(18)
            f.platform.listener.onResult(words)

            answerPieces(f, null, words)

            assertDelivered(f, words, mode)
        }

    /** A 150 ms quiet word stays for Retry even when only two 100 ms frames contain it. */
    @Test
    fun aBriefQuietWordStaysForRetry() {
        val tail = room(4) + dictationPcm(List(2) { MURMUR }).copyOf(DICTATION_LEVEL_FRAME_BYTES * 3 / 2)
        assertReplayKeepsTheUnheardAudio("Erin", "Erin", tail)
    }

    /** Retry hears new and following audio in one request, with the original words kept in the recovered draft. */
    @Test
    fun retryHearsTheUnresolvedWordWithTheAudioThatFollows() =
        withPasteAndSend { mode ->
            val f = recording(dictationSpeech(12), anchoredBuffer())
            f.platform.useRealFollowingAudioRetry = true
            val tail = room(4) + murmur() + room(5)
            val later = dictationSpeech(4)
            capture(f, tail)
            assertTrue(f.platform.audioBuffer!!.sealCurrentIfAtLeast(2))
            capture(f, later)
            finish(f, mode)
            val words = dictationWords(18)
            f.platform.listener.onResult(words)
            answerPieces(f, null)
            f.scheduler.advanceBy(RESTART_MILLIS)
            val replay = f.platform.session
            val replayRequest = checkNotNull(replay.callerAudioRequest())
            assertTrue(replayRequest.replacedSpanId != null)
            assertArrayEquals(tail, replayRequest.chunk.pcm)
            f.platform.listener.onResult(words)
            assertEquals(words, assertKeptForRetry(f).retainedTranscript)
            assertEquals(1, replay.retriedCallerAudioWithFollowingAudio)

            val sessionsBeforeRetry = f.platform.sessions.size
            f.controller.retry()
            f.scheduler.advanceBy(RESTART_MILLIS)
            assertEquals(sessionsBeforeRetry + 1, f.platform.sessions.size)
            val retried = checkNotNull(f.platform.session.callerAudioRequest())
            assertNull(retried.replacedSpanId)
            assertArrayEquals(tail + later, retried.chunk.pcm)
            val recovered = "quiet word and the next sentence"
            f.platform.listener.onResult(recovered)

            // A failed Send returns to the composer so Retry cannot submit the draft.
            assertDelivered(f, "$words $recovered")
        }

    @Test
    fun aSpacingOnlyReplayKeepsTheMutteredAudioForRetry() {
        assertReplayKeepsTheUnheardAudio("bookshop", "book shop")
    }

    @Test
    fun aCorrectionOnlyReplayKeepsTheMutteredAudioForRetry() {
        assertReplayKeepsTheUnheardAudio("Erin", "Aaron")
    }

    /** A quiet word can occupy the entire tail and still be louder than a pause in the same recording. */
    @Test
    fun aUniformMutterWithoutAPauseStaysForRetry() {
        assertReplayKeepsTheUnheardAudio("Erin", "Erin", tail = murmur())
    }

    /** Correcting a name does not settle new audio that remains at speech level throughout the tail. */
    @Test
    fun aUniformSpokenTailStaysForRetryAfterAnEarlierCorrection() {
        val tail = dictationPcm(List(10) { SPEECH_LEVEL })
        assertReplayKeepsTheUnheardAudio("Erin", "Aaron", tail)
    }

    private fun assertReplayKeepsTheUnheardAudio(
        original: String,
        correction: String,
        tail: ByteArray = room(4) + murmur() + room(5),
    ) = withPasteAndSend { mode ->
        val f = recording(dictationSpeech(12), anchoredBuffer())
        f.platform.useRealFollowingAudioRetry = true
        capture(f, tail)
        finish(f, mode)
        val words = dictationWords(18).replace("w100007", original)
        f.platform.listener.onResult(words)

        answerPieces(f, null, words.replace(original, correction))

        assertEquals(words, assertKeptForRetry(f).retainedTranscript)
        val sessionsBeforeRetry = f.platform.sessions.size
        f.controller.retry()
        f.scheduler.advanceBy(RESTART_MILLIS)
        assertEquals(sessionsBeforeRetry + 1, f.platform.sessions.size)
        val request = checkNotNull(f.platform.session.callerAudioRequest())
        assertNull(request.replacedSpanId)
        assertArrayEquals(tail, request.chunk.pcm)
    }

    @Test
    fun punctuationAloneCannotMakeTheNextQuietWordSoundLikeRoomNoise() =
        withPasteAndSend { mode ->
            val f = recording(dictationSpeech(6, voice = LOUD_VOICE), anchoredBuffer())
            capture(f, room(4) + murmur() + room(5))
            finish(f, mode)
            f.platform.listener.onResult("?")
            answerPieces(f, null)
            f.scheduler.advanceBy(RESTART_MILLIS)
            val replay = f.platform.session.callerAudioRequest()
            assertTrue(replay?.replacedSpanId != null)

            untilItEnds(f) { f.platform.listener.onError(ConversationDictationFailure.NoMatch) }

            assertEquals("?", assertKeptForRetry(f).retainedTranscript)
        }

    /** Next to a quiet voice the same room is no longer clearly below it. */
    @Test
    fun aQuietVoiceKeepsTheAudioOfItsPause() =
        withPasteAndSend { mode ->
            val f = longRequestThen(room(10), mode, dictationSpeech(50, voice = QUIET_VOICE))
            assertTailIsKept(f)
        }

    @Test
    fun aQuietRecognizedRequestKeepsTheUnheardWordAfterLoudSpeech() =
        withPasteAndSend { mode ->
            val f = recording(dictationSpeech(50))
            capture(f, dictationSpeech(12, voice = 60, room = ROOM))
            assertTrue(f.platform.audioBuffer!!.sealCurrentIfAtLeast(2))
            capture(f, room(4) + dictationPcm(List(10) { 120 }) + room(5))
            finish(f, mode)
            val first = dictationWords(80)
            val quiet = dictationWords(10, 80)
            f.platform.listener.onResult(first)

            answerPieces(f, quiet)
            f.scheduler.advanceBy(RESTART_MILLIS)
            untilItEnds(f) { f.platform.listener.onError(ConversationDictationFailure.NoMatch) }

            assertEquals("$first $quiet", assertKeptForRetry(f).retainedTranscript)
        }

    /** A slammed door in the request with the words does not make the quiet voice in it loud. */
    @Test
    fun aLoudNoiseDoesNotCountAsTheVoice() =
        withPasteAndSend { mode ->
            val spoken = dictationPcm(listOf(DOOR)) + dictationSpeech(50, voice = QUIET_VOICE)
            assertTailIsKept(longRequestThen(room(10), mode, spoken))
        }

    @Test
    fun aClickInQuietRecognizedSpeechKeepsTheUnheardTailForRetry() {
        val spoken = dictationSpeech(50, voice = 60, room = ROOM)
        val click = 16_000
        spoken[0] = click.toByte()
        spoken[1] = (click shr 8).toByte()

        assertClickDoesNotSetVoiceLevel(spoken, clickFrames = 1)
    }

    @Test
    fun aClickAcrossTheFrameBoundaryKeepsTheUnheardTailForRetry() {
        val spoken = dictationSpeech(50, voice = 60, room = ROOM)
        val click = dictationPcm(listOf(16_000)).copyOf(DICTATION_LEVEL_FRAME_BYTES / 5)
        click.copyInto(spoken, destinationOffset = DICTATION_LEVEL_FRAME_BYTES - click.size / 2)

        assertClickDoesNotSetVoiceLevel(spoken, clickFrames = 2)
    }

    private fun assertClickDoesNotSetVoiceLevel(
        spoken: ByteArray,
        clickFrames: Int,
    ) = withPasteAndSend { mode ->
        assertEquals(clickFrames, checkNotNull(conversationDictationVoice(spoken)).frames)
        val tail = room(4) + murmur() + room(5)
        val f = longRequestThen(tail, mode, spoken)

        assertTailIsKept(f)
        f.controller.retry()
        f.scheduler.advanceBy(RESTART_MILLIS)
        assertArrayEquals(tail, checkNotNull(f.platform.session.callerAudioRequest()).chunk.pcm)
    }

    /** Above the level of speech nothing is let go, however loud the voice was. */
    @Test
    fun aLoudPauseKeepsItsAudioEvenNextToALoudVoice() =
        withPasteAndSend { mode ->
            val spoken = dictationSpeech(50, voice = LOUD_VOICE)
            assertTailIsKept(longRequestThen(dictationPcm(List(100) { SPEECH_LEVEL }), mode, spoken))
        }

    /** The speech app has to hear all of the pause before its answer counts. */
    @Test
    fun aPauseThatWasNotFullyHeardKeepsItsAudio() =
        withPasteAndSend { mode ->
            val f = longRequestThen(room(10), mode)
            assertTailIsKept(f) { it.platform.session.callerAudioFeedComplete = false }
        }

    /** Bytes waiting in the provider pipe cannot make a quiet tail expendable after Send. */
    @Test
    fun aBlankWithUnreadTailKeepsTheOriginalAudioAfterSend() {
        val tail = room(10)
        val f = longRequestThen(tail, ConversationDictationDeliveryMode.SendOnFinish)
        assertTailIsKept(f) {
            assertTrue(it.platform.session.callerAudioFullyFed())
            it.platform.session.callerAudioPipeDrained = false
        }

        f.controller.retry()
        f.scheduler.advanceBy(RESTART_MILLIS)
        assertArrayEquals(tail, checkNotNull(f.platform.session.callerAudioRequest()).chunk.pcm)
    }

    /** A speech app that fails says nothing about the pause. */
    @Test
    fun aFailureInThePauseIsStillAFailure() =
        withPasteAndSend { mode ->
            val f = longRequestThen(room(10), mode)
            untilItEnds(f) { f.platform.listener.onError(ConversationDictationFailure.Unknown) }

            val failed = assertKeptForRetry(f)
            assertEquals(ConversationDictationFailure.Unknown, failed.cause ?: failed.reason)
        }

    /** The level of the voice is still known when Retry hears the pause that failed before. */
    @Test
    fun retryAfterAFailureInThePauseEndsWithoutAnError() {
        val f = longRequestThen(room(10), ConversationDictationDeliveryMode.PasteIntoDraft)
        untilItEnds(f) { f.platform.listener.onError(ConversationDictationFailure.Unknown) }

        f.controller.retry()
        answerPieces(f, null)

        assertDelivered(f, dictationWords(80))
    }

    /** Without a voice anywhere nothing says how loud the room may be, so it ends as it always did. */
    @Test
    fun aRecordingWithoutAnyVoiceStillEndsWithNoSpeech() =
        withPasteAndSend { mode ->
            val f = recording(room(30))
            finish(f, mode)
            untilItEnds(f) { f.platform.listener.onError(ConversationDictationFailure.NoMatch) }

            val failed = f.controller.state as ConversationDictationState.Failed
            assertTrue("${failed.reason}", failed.reason.isEmptyRecognition)
            assertEquals("", failed.retainedTranscript.orEmpty())
        }

    /** Answers 50 seconds of [spoken] audio, and leaves the request with [tail] open after Paste or Send. */
    private fun longRequestThen(
        tail: ByteArray,
        mode: ConversationDictationDeliveryMode,
        spoken: ByteArray = dictationSpeech(50),
    ): Fixture {
        val f = recording(spoken)
        capture(f, tail)
        finish(f, mode)
        f.platform.listener.onResult(dictationWords(80))
        f.scheduler.advanceBy(RESTART_MILLIS)
        return f
    }

    /** Every attempt at the last request finds nothing, and then its audio waits for Retry beside the text. */
    private fun assertTailIsKept(
        f: Fixture,
        beforeEachAnswer: (Fixture) -> Unit = {},
    ) {
        untilItEnds(f) {
            beforeEachAnswer(f)
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        }
        assertEquals(dictationWords(80), assertKeptForRetry(f).retainedTranscript)
    }

    /** Gives [answer] to every request until the dictation comes to rest. */
    private fun untilItEnds(
        f: Fixture,
        answer: () -> Unit,
    ) {
        repeat(ATTEMPTS) {
            if (f.controller.state is ConversationDictationState.Failed) return
            answer()
            f.scheduler.advanceBy(RESTART_MILLIS)
        }
        assertTrue("${f.controller.state}", f.controller.state is ConversationDictationState.Failed)
    }

    /** Length of the audio in the current request, including what is heard a second time as context. */
    private fun seconds(f: Fixture) =
        f.platform.session
            .callerAudioRequest()!!
            .pcmParts
            .sumOf { it.pcm.size } / PCM_BYTES_PER_SECOND

    @Suppress("ktlint:standard:function-signature") // One line would pass 120 columns.
    private fun withPasteAndSend(
        test: (ConversationDictationDeliveryMode) -> Unit,
    ) = ConversationDictationDeliveryMode.entries.forEach(test)

    private fun room(seconds: Int) = dictationPcm(List(seconds * 10) { if (it % 2 == 0) ROOM else ROOM / 2 })

    private fun murmur() = dictationPcm(List(10) { MURMUR })

    private fun anchoredBuffer() = ConversationDictationAudioChunkBuffer(sessionId = 1L)

    private companion object {
        const val ATTEMPTS = 8

        /** Peaks of 16-bit samples. The room is the level measured on a phone in a quiet home. */
        const val ROOM = 40
        const val MURMUR = 400
        const val QUIET_VOICE = 300
        const val LOUD_VOICE = 20_000
        const val DOOR = 25_000
        const val SPEECH_LEVEL = 700
    }
}
