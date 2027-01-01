package dev.ipf.whitenoise.android.audio

import android.content.Context
import android.os.Bundle
import android.speech.SpeechRecognizer
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.lostReplyTarget
import dev.ipf.whitenoise.android.state.resolveConversationDictationReplyTarget
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A second hearing costs time and holds audio longer. It must not break what a long dictation promises meanwhile. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationSecondHearingLimitsTest : ConversationDictationRecordedAudioHarness() {
    /** A failed standalone Retry keeps the last word available without repeating the earlier full replay. */
    @Test
    fun noMatchOnRetryKeepsTheFinalWordWithoutReattachingRejectedContext() {
        for (mode in ConversationDictationDeliveryMode.entries) {
            val f = recording(dictationSpeech(12), ConversationDictationAudioChunkBuffer(sessionId = 1L))
            f.platform.useRealFollowingAudioRetry = true
            val tail = dictationPcm(List(10) { 400 })
            val words = dictationWords(18)
            capture(f, tail)
            finish(f, mode)
            f.platform.listener.onResult(words)
            answerPieces(f, null, words)
            assertEquals(words, assertKeptForRetry(f).retainedTranscript)

            f.controller.retry()
            answerPieces(f, null)
            f.scheduler.advanceBy(RESTART_MILLIS)
            val standalone = checkNotNull(f.platform.session.callerAudioRequest())
            assertNull(standalone.replacedSpanId)
            assertArrayEquals(tail, standalone.chunk.pcm)
            f.platform.listener.onResult("quiet word")

            assertDelivered(f, "$words quiet word")
        }
    }

    /** Two explicit Retries exhaust their own attempts, and Discard keeps the saved words. */
    @Test
    fun repeatedBlankRetriesKeepTheDraftAndTheSameAudioUntilDiscard() {
        for (mode in ConversationDictationDeliveryMode.entries) {
            val f = recording(dictationSpeech(12), ConversationDictationAudioChunkBuffer(sessionId = 1L))
            f.platform.useRealFollowingAudioRetry = true
            val tail = dictationPcm(List(10) { 400 })
            val words = dictationWords(18)
            capture(f, tail)
            finish(f, mode)
            f.platform.listener.onResult(words)
            answerPieces(f, null, words)
            val failure = assertKeptForRetry(f)
            repeat(2) {
                val sessions = f.platform.sessions.size
                f.controller.retry()
                repeat(3) {
                    f.scheduler.advanceBy(RESTART_MILLIS)
                    val request = checkNotNull(f.platform.session.callerAudioRequest())
                    assertNull(request.replacedSpanId)
                    assertArrayEquals(tail, request.chunk.pcm)
                    f.platform.listener.onError(ConversationDictationFailure.NoMatch)
                }
                f.scheduler.advanceBy(RESTART_MILLIS)
                assertEquals(sessions + 3, f.platform.sessions.size)
                assertEquals(failure.sessionId, assertKeptForRetry(f).sessionId)
                assertEquals(words, f.drafts.getValue(key()).text)
            }
            f.platform.tracksCallerAudioDisposal = true
            f.controller.discardComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
            assertEquals(1, f.platform.discardedCallerAudio)
            assertDelivered(f, words)
        }
    }

    /** A correction over a brief click leaves the original voice level available for subsequent quiet speech. */
    @Test
    fun aBriefClickInACorrectionDoesNotRaiseTheVoiceReference() {
        val f = recording(dictationSpeech(12), ConversationDictationAudioChunkBuffer(sessionId = 1L))
        val click = dictationPcm(listOf(25_000)).copyOf(DICTATION_LEVEL_FRAME_BYTES / 5)
        val pause = click + ByteArray(PCM_BYTES_PER_SECOND * 2)
        capture(f, pause)
        assertTrue(f.platform.audioBuffer!!.sealCurrentIfAtLeast(pause.size))
        val words = dictationWords(18).replace("w100007", "Erin")
        f.platform.listener.onResult(words)
        val earlierLevel = f.controller.recognition.voiceLevel
        assertTrue(earlierLevel > 0f)
        val correction = words.replace("Erin", "Aaron")

        answerPieces(f, null, correction)

        assertEquals(earlierLevel, f.controller.recognition.voiceLevel, 0f)
        assertTrue(f.controller.captureInProgress)
    }

    /** Every ending stops a slow service from hearing more audio again after five minutes, and no words are lost. */
    @Test
    fun aSlowServiceStopsHearingAgainAfterItsTime() {
        val endings =
            listOf<Pair<ConversationDictationDeliveryMode, (Fixture) -> Unit>>(
                ConversationDictationDeliveryMode.PasteIntoDraft to { finish(it) },
                ConversationDictationDeliveryMode.SendOnFinish to {
                    finish(it, ConversationDictationDeliveryMode.SendOnFinish)
                },
                ConversationDictationDeliveryMode.PasteIntoDraft to {
                    it.platform.audioBuffer!!.finish()
                    it.controller.stopWithDeliveryMode(null, automatic = true)
                },
            )
        for ((mode, end) in endings) {
            val f = tenMinutes()
            end(f)

            repeat(2) { minute -> slowSecondHearing(f, minute) }
            (2..9).forEach { minute -> slowAnswer(f, dictationWords(2, minute * WORDS)) }

            val firstTexts = (2..9).joinToString(" ") { dictationWords(2, it * WORDS) }
            assertDelivered(f, dictationWords(2 * WORDS) + " " + firstTexts, mode)
            assertEquals(16, f.platform.sessions.size)
            assertEquals(0, f.platform.audioBuffer!!.bufferedBytes)
        }
    }

    /** A fast service hears all ten waiting minutes again. */
    @Test
    fun aFastServiceHearsTenWaitingMinutesAgain() {
        val f = tenMinutes()
        finish(f)

        repeat(10) { minute -> answerPieces(f, dictationWords(2, minute * WORDS), *pieces(minute)) }

        assertDelivered(f, dictationWords(10 * WORDS))
        assertEquals(40, f.platform.sessions.size)
    }

    /** Waiting minutes that are heard for the first time take nothing from the time for second hearings. */
    @Test
    fun aSlowFirstHearingLeavesTheTimeForASecondOne() {
        val f = tenMinutes()
        finish(f)

        repeat(9) { minute -> slowAnswer(f, dictationWords(WORDS, minute * WORDS)) }
        slowSecondHearing(f, 9)

        assertDelivered(f, dictationWords(10 * WORDS))
        assertEquals(13, f.platform.sessions.size)
    }

    /** Second hearings before Paste cost nothing, and one that runs at that moment counts from there. */
    @Test
    fun onlyTheTimeAfterPasteCounts() {
        val f = recording(dictationSpeech(60))
        repeat(4) { capture(f, dictationSpeech(60)) }

        slowSecondHearing(f, 0)
        slowAnswer(f, dictationWords(2, WORDS))
        pieces(1).take(2).forEach { slowAnswer(f, it) }
        f.scheduler.advanceBy(RESTART_MILLIS)
        f.platform.listener.onReady()
        f.scheduler.advanceBy(3 * SLOW_ANSWER_MILLIS)
        finish(f)
        f.scheduler.advanceBy(SLOW_ANSWER_MILLIS)
        f.platform.listener.onResult(pieces(1).last())
        slowSecondHearing(f, 2)
        (3..4).forEach { minute -> slowAnswer(f, dictationWords(2, minute * WORDS)) }

        val firstTexts = dictationWords(2, 3 * WORDS) + " " + dictationWords(2, 4 * WORDS)
        assertDelivered(f, dictationWords(3 * WORDS) + " " + firstTexts)
    }

    /** The next recording has all of its own time. */
    @Test
    fun theNextRecordingHasItsOwnTime() {
        val f = recording(dictationSpeech(60))
        repeat(2) { capture(f, dictationSpeech(60)) }
        finish(f)
        repeat(2) { minute -> slowSecondHearing(f, minute) }
        slowAnswer(f, dictationWords(2, 2 * WORDS))
        assertDelivered(f, dictationWords(2 * WORDS + 2))

        f.drafts[key()] = TextFieldValue("")
        f.platform.audioBuffer = continuousBuffer()
        f.platform.pendingCallerAudio = true
        capture(f, dictationSpeech(60))
        assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue("")))
        finish(f)
        slowSecondHearing(f, 0)

        assertDelivered(f, dictationWords(WORDS))
    }

    /** Without time for a second hearing, a minute without words waits for Retry, which hears it in pieces. */
    @Test
    fun retryHasItsOwnTime() {
        val f = recording(dictationSpeech(60))
        repeat(2) { capture(f, dictationSpeech(60)) }
        finish(f)
        repeat(2) { minute -> slowSecondHearing(f, minute) }
        val asked = f.platform.sessions.size
        answerPieces(f, null, null, null)

        val kept = assertKeptForRetry(f)
        assertEquals(dictationWords(2 * WORDS), kept.retainedTranscript)
        assertEquals(asked + 3, f.platform.sessions.size)
        f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
        answerPieces(f, null, *pieces(2))

        assertDelivered(f, dictationWords(3 * WORDS))
    }

    /** Without time for a second hearing, much quiet speech without words is not taken for the noise of the room. */
    @Test
    fun quietSpeechWithoutTimeForASecondHearingKeepsItsAudio() {
        val f = recording(dictationSpeech(60))
        capture(f, dictationSpeech(60))
        capture(f, dictationSpeech(60, voice = 262, room = 40))
        finish(f, ConversationDictationDeliveryMode.SendOnFinish)
        repeat(2) { minute -> slowSecondHearing(f, minute) }
        answerPieces(f, null, null, null)

        assertEquals(dictationWords(2 * WORDS), assertKeptForRetry(f).retainedTranscript)
    }

    /** Coalescing would move the quietest fifth of the request into its speech and allow it to be discarded. */
    @Test
    fun quietSpeechAfterTheCapKeepsItsExactBoundaries() {
        val quietlySpoken = dictationPcm(List(100) { 40 } + List(350) { 262 })
        val f = recording(dictationSpeech(60))
        capture(f, dictationSpeech(60))
        capture(f, quietlySpoken)
        assertTrue(f.platform.audioBuffer!!.sealCurrentIfAtLeast(2))
        capture(f, dictationPcm(List(150) { 262 }))
        f.platform.useRealFollowingAudioRetry = true
        finish(f, ConversationDictationDeliveryMode.SendOnFinish)
        repeat(2) { minute -> slowSecondHearing(f, minute) }

        repeat(3) {
            f.scheduler.advanceBy(RESTART_MILLIS)
            val chunk = checkNotNull(f.platform.session.callerAudioRequest()).chunk
            assertTrue(chunk.pcm.contentEquals(quietlySpoken))
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        }

        assertEquals(dictationWords(2 * WORDS), assertKeptForRetry(f).retainedTranscript)
    }

    /** What the service says about its own answer changes nothing when the answer has as many words as the voice. */
    @Test
    fun aCompleteAnswerFlaggedIncompleteIsAcceptedAtOnce() {
        val f = recording(dictationSpeech(60))
        finish(f)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val recognizer = SpeechRecognizer.createSpeechRecognizer(context, offlineSpeechRecognitionService)
        val session =
            AndroidConversationDictationPlatformSession(
                recognizer = recognizer,
                callerAudio = null,
                listener = f.platform.listener,
                offline = null,
                providerIsCurrent = { true },
            )
        session.start()
        shadowOf(context.mainLooper).idle()

        shadowOf(recognizer).triggerOnResults(
            Bundle().apply {
                putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(dictationWords(WORDS)))
                putBoolean("dev.notune.transcribe.extra.INCOMPLETE", true)
            },
        )
        shadowOf(context.mainLooper).idle()

        assertDelivered(f, dictationWords(WORDS))
        assertEquals(1, f.platform.sessions.size)
        session.destroy()
    }

    /** The pieces replace the request in the buffer, so a second hearing takes no room from the recording. */
    @Test
    fun aSecondHearingHoldsNoMoreAudioThanTheFirst() {
        val f = recording(dictationSpeech(60))
        capture(f, dictationSpeech(30))
        val before = f.platform.audioBuffer!!.bufferedBytes

        f.platform.listener.onResult("w100000")

        assertEquals(before, f.platform.audioBuffer!!.bufferedBytes)
    }

    /** Without memory for the pieces the text there is counts, as it would without a second hearing. */
    @Test
    fun aHeapTooFullToSplitAcceptsTheFirstText() {
        var full = false
        val f =
            recording(
                dictationSpeech(60),
                continuousBuffer(
                    ConversationDictationAudioMemory(MAX_DICTATION_BUFFER_BYTES, { Long.MAX_VALUE }) { size ->
                        if (full) throw OutOfMemoryError()
                        ByteArray(size)
                    },
                ),
            )
        finish(f)
        full = true

        f.platform.listener.onResult("w100000 w100001")

        assertDelivered(f, "w100000 w100001")
        assertEquals(1, f.platform.sessions.size)
    }

    /** Send of a recording that ended by itself still waits for review when its text came from a second hearing. */
    @Test
    fun sendOfACutShortRecordingStillWaitsForReview() {
        val f = recording(dictationSpeech(60))
        f.controller.followUp.blockedSendSessionId = f.controller.state.sessionId
        finish(f, ConversationDictationDeliveryMode.SendOnFinish)

        f.platform.listener.onResult("w100000 w100001")
        answerPieces(f, dictationWords(35), dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
    }

    /** The reply is deleted while the pieces are heard: the rest of the audio stays, and Retry uses the draft. */
    @Test
    fun aReplyDeletedDuringTheSecondHearingKeepsTextAndAudio() {
        var replyAvailable = true
        val f = recording(dictationSpeech(60), replyTo = REPLY_MESSAGE_ID) { replyAvailable }
        finish(f)
        f.platform.listener.onResult("w100000 w100001")
        f.scheduler.advanceBy(RESTART_MILLIS)
        replyAvailable = false
        f.platform.listener.onResult(dictationWords(35))

        assertKeptForRetry(f)
        f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
        answerPieces(f, dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
    }

    /** The reply is already gone when the thin text arrives, so no second hearing starts for it. */
    @Test
    fun aReplyDeletedBeforeTheThinTextKeepsTheAudio() {
        var replyAvailable = true
        val f = recording(dictationSpeech(60), replyTo = REPLY_MESSAGE_ID) { replyAvailable }
        finish(f)
        replyAvailable = false
        f.platform.listener.onResult("w100000 w100001")
        val asked = f.platform.sessions.size
        f.scheduler.advanceBy(RESTART_MILLIS)

        assertKeptForRetry(f)
        assertEquals(asked, f.platform.sessions.size)
        f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
        answerPieces(f, dictationWords(35), dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
    }

    /** The reply is deleted before a piece comes back without words. Nothing more is asked, and nothing is let go. */
    @Test
    fun aBlankPieceAfterTheReplyWasDeletedKeepsTheAudio() {
        var replyAvailable = true
        val pause = dictationPcm(List(440) { ROOM_AMPLITUDE })
        for (audio in listOf(dictationSpeech(60), dictationSpeech(16) + pause)) {
            replyAvailable = true
            val f = recording(audio, replyTo = REPLY_MESSAGE_ID) { replyAvailable }
            finish(f)
            f.platform.listener.onResult("w100000 w100001")
            answerPieces(f, dictationWords(5))
            f.scheduler.advanceBy(RESTART_MILLIS)
            val asked = f.platform.sessions.size
            val held = f.platform.audioBuffer!!.bufferedBytes

            replyAvailable = false
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            f.scheduler.advanceBy(RESTART_MILLIS)

            assertKeptForRetry(f)
            assertEquals(asked, f.platform.sessions.size)
            assertEquals(held, f.platform.audioBuffer!!.bufferedBytes)
        }
    }

    @Test
    fun removingTheMountedReplyKeepsTheUnheardAudioForTheDraft() = assertMountedRemovalKeepsAudio(editing = false)

    @Test
    fun removingTheMountedEditKeepsTheUnheardAudioForTheDraft() = assertMountedRemovalKeepsAudio(editing = true)

    /** The first recovery write can fail while the target remains selected. Retry still goes to the draft. */
    @Test
    fun retryAfterADeletedReplyAndARefusedDraftWriteKeepsTheWholeRecording() {
        assertMountedRemovalKeepsAudio(editing = false, refuseFirstWrite = true)
    }

    /** The chat draft can take the rest of the audio while the deleted editor is still on screen. */
    @Test
    fun retryAfterADeletedEditAndARefusedDraftWriteKeepsTheWholeRecording() {
        assertMountedRemovalKeepsAudio(editing = true, refuseFirstWrite = true)
    }

    /** The open reply still belongs to the recording when its message disappears, even before recording begins. */
    @Test
    fun aDeletedMountedReplyDoesNotStopOrdinaryRecording() {
        for (removeBeforeStart in listOf(false, true)) {
            val chat = mountedTarget(editing = false)
            if (removeBeforeStart) chat.deletedMessageIds += REPLY_MESSAGE_ID
            val f =
                recording(
                    dictationSpeech(12),
                    replyTo = REPLY_MESSAGE_ID,
                    replyDeleted = chat::lostReplyTarget,
                ) {
                    val target = resolveConversationDictationReplyTarget(listOf(chat), ACCOUNT, GROUP, REPLY_MESSAGE_ID)
                    target.available == true
                }
            if (!removeBeforeStart) chat.deletedMessageIds += REPLY_MESSAGE_ID
            capture(f, dictationSpeech(12))
            assertTrue(f.platform.audioBuffer!!.sealCurrentIfAtLeast(2))
            f.platform.listener.onResult(dictationWords(24))
            f.scheduler.advanceBy(RESTART_MILLIS)

            assertTrue(f.controller.captureInProgress)
            assertEquals(2, f.platform.sessions.size)
            finish(f)
            f.platform.listener.onResult(dictationWords(24, 24))
            assertDelivered(f, dictationWords(48))
            chat.onCleared()
        }
    }

    /** An open deleted edit can still record, until the person chooses to finish. */
    @Test
    fun aDeletedMountedEditDoesNotStopOrdinaryRecording() {
        for (removeBeforeStart in listOf(false, true)) {
            val chat = mountedTarget(editing = true)
            if (removeBeforeStart) chat.deletedMessageIds += REPLY_MESSAGE_ID
            val f = recording(dictationSpeech(12), mountedEdit = chat.unsavedEdits)
            if (!removeBeforeStart) chat.deletedMessageIds += REPLY_MESSAGE_ID
            capture(f, dictationSpeech(12))
            assertTrue(f.platform.audioBuffer!!.sealCurrentIfAtLeast(2))
            f.platform.listener.onResult(dictationWords(24))
            f.scheduler.advanceBy(RESTART_MILLIS)

            assertTrue(f.controller.captureInProgress)
            assertEquals(2, f.platform.sessions.size)
            finish(f)
            f.platform.listener.onResult(dictationWords(24, 24))
            assertEquals(dictationWords(48), f.drafts.getValue(key()).text)
            assertFalse(f.platform.audioBuffer!!.hasPending)
            chat.onCleared()
        }
    }

    private fun assertMountedRemovalKeepsAudio(
        editing: Boolean,
        refuseFirstWrite: Boolean = false,
    ) {
        val chat = mountedTarget(editing)
        var allowWrite = !refuseFirstWrite
        val reply = REPLY_MESSAGE_ID.takeUnless { editing }
        val f =
            recording(
                dictationSpeech(60),
                replyTo = reply,
                mountedEdit = chat.unsavedEdits.takeIf { editing },
                replyDeleted = chat::lostReplyTarget,
                allowDraftWrite = { allowWrite },
            ) {
                resolveConversationDictationReplyTarget(listOf(chat), ACCOUNT, GROUP, reply).available == true
            }
        finish(f)
        f.platform.listener.onResult("w100000 w100001")
        answerPieces(f, dictationWords(35))
        f.scheduler.advanceBy(RESTART_MILLIS)
        val asked = f.platform.sessions.size
        val held = f.platform.audioBuffer!!.bufferedBytes

        chat.deletedMessageIds += REPLY_MESSAGE_ID
        assertEquals(REPLY_MESSAGE_ID, if (editing) chat.editingMessageId else chat.replyingTo?.messageIdHex)
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        f.scheduler.advanceBy(RESTART_MILLIS)

        assertEquals(dictationWords(35), assertKeptForRetry(f).retainedTranscript)
        assertEquals(asked, f.platform.sessions.size)
        assertEquals(held, f.platform.audioBuffer!!.bufferedBytes)
        assertEquals(if (refuseFirstWrite) "" else dictationWords(35), f.drafts.getValue(key()).text)
        allowWrite = true
        if (refuseFirstWrite) {
            assertFalse(f.controller.recoveryHandedToComposer)
            assertTrue(f.controller.canRetryRetainedAudio)
            f.controller.retry()
            f.scheduler.advanceBy(RESTART_MILLIS)
            assertEquals(asked + 1, f.platform.sessions.size)
        } else {
            assertTrue(f.controller.recoveryHandedToComposer)
            f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
        }
        answerPieces(f, dictationWords(35, 35), dictationWords(35, 70))
        assertDelivered(f, dictationWords(105))
        chat.onCleared()
    }

    /** The reply is deleted while the next attempt waits for its start, after an empty answer and after a failure. */
    @Test
    fun aReplyDeletedBeforeTheNextAttemptStartsKeepsTheAudio() {
        for (failure in listOf(ConversationDictationFailure.NoMatch, ConversationDictationFailure.RecognizerBusy)) {
            var replyAvailable = true
            val f = recording(dictationSpeech(60), replyTo = REPLY_MESSAGE_ID) { replyAvailable }
            finish(f)
            f.platform.listener.onResult("w100000 w100001")
            f.scheduler.advanceBy(RESTART_MILLIS)
            val asked = f.platform.sessions.size

            f.platform.listener.onError(failure)
            replyAvailable = false
            f.scheduler.advanceBy(20 * RESTART_MILLIS)

            assertKeptForRetry(f)
            assertEquals("$failure", asked, f.platform.sessions.size)
        }
    }

    /** Send ends the recording during a second hearing, so quiet speech must now be far below the voice before it. */
    @Test
    fun sendDuringASecondHearingKeepsQuietSpeech() {
        val f = recording(dictationSpeech(60, voice = 1_640))
        f.platform.listener.onResult(dictationWords(WORDS))
        capture(f, dictationSpeech(60, voice = 490, room = 40))
        answerPieces(f, null)
        assertTrue(f.platform.audioBuffer!!.hasPending)

        finish(f, ConversationDictationDeliveryMode.SendOnFinish)
        answerPieces(f, null, null, null)

        assertEquals(dictationWords(WORDS), assertKeptForRetry(f).retainedTranscript)
    }

    @Test
    fun providerErrorsBeforeTheFirstBlankKeepTheVoicedPieceForRetry() {
        for (mode in ConversationDictationDeliveryMode.entries) {
            val f = recording(dictationSpeech(60))
            val first = dictationWords(5)
            finish(f, mode)
            f.platform.listener.onResult(first)

            repeat(2) {
                f.scheduler.advanceBy(RESTART_MILLIS)
                f.platform.listener.onError(ConversationDictationFailure.Unknown)
            }
            f.scheduler.advanceBy(RESTART_MILLIS)
            val piece = checkNotNull(f.platform.session.callerAudioRequest()).chunk
            val samples = piece.pcm.copyOf()
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)

            assertEquals(first, assertKeptForRetry(f).retainedTranscript)
            assertTrue(f.platform.audioBuffer!!.hasPending)
            assertTrue(samples.contentEquals(piece.pcm))
        }
    }

    /** Provider failures use the piece's budget while the microphone is still recording as well. */
    @Test
    fun providerErrorsAndABlankUseAllThreeAttemptsWhileRecording() {
        livePieceKeepsAudioAfterTwoErrorsAndABlank(ConversationDictationFailure.Unknown)
    }

    /** A fully fed first blank starts a fresh retry budget for the first piece while the microphone stays open. */
    @Test
    fun aBlankSplitStartsAFreshBudgetAfterFirstPassNetworkErrors() {
        val f = recording(dictationSpeech(60))
        val initial = checkNotNull(f.platform.session.callerAudioRequest()).chunk
        val network = ConversationDictationFailure.Network
        for (delay in listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L)) {
            f.platform.listener.onError(network)
            f.scheduler.advanceBy(delay)
            assertTrue(f.controller.captureInProgress)
            assertEquals(initial.chunkId, checkNotNull(f.platform.session.callerAudioRequest()).chunk.chunkId)
        }
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        f.scheduler.advanceBy(RESTART_MILLIS)
        val piece = checkNotNull(f.platform.session.callerAudioRequest()).chunk
        assertTrue(piece.lastSampleExclusive < initial.lastSampleExclusive)
        val audio = piece.pcm.copyOf()

        for (delay in listOf(500L, 1_000L)) {
            f.platform.listener.onError(network)
            f.scheduler.advanceBy(delay)
            assertTrue(f.controller.captureInProgress)
            assertEquals(piece.chunkId, checkNotNull(f.platform.session.callerAudioRequest()).chunk.chunkId)
        }
        val attempts = f.platform.sessions.size
        f.platform.listener.onError(network)
        f.scheduler.advanceBy(RESTART_MILLIS)

        assertKeptForRetry(f)
        assertEquals(attempts, f.platform.sessions.size)
        val buffer = checkNotNull(f.platform.audioBuffer)
        val retained = checkNotNull(buffer.peekNext(followingBytes = 0))
        assertEquals(piece.chunkId, retained.chunkId)
        assertArrayEquals(audio, retained.pcm)
    }

    @Test
    fun temporaryServerErrorsUseTheLivePieceBudget() {
        livePieceKeepsAudioAfterTwoErrorsAndABlank(ConversationDictationFailure.ProviderUnavailable)
    }

    @Test
    fun watchdogExpiryUsesTheLivePieceBudget() {
        livePieceKeepsAudioAfterTwoErrorsAndABlank(ConversationDictationFailure.TimedOut)
    }

    /** Two startup watchdogs use two attempts even when the feeder has yet to claim the pending piece. */
    @Test
    fun startupTimeoutsUseThePendingPieceBudget() {
        val f = recording(dictationSpeech(60))
        val firstPass = dictationWords(5)
        f.platform.unclaimedCallerAudio = true
        f.platform.listener.onResult(firstPass)
        repeat(2) { attempt ->
            f.scheduler.advanceBy(4 * RESTART_MILLIS)
            assertTrue(f.controller.captureInProgress)
            assertNull(f.platform.session.callerAudioRequest())
            assertNull(f.platform.session.callerAudioChunkId())
            val state = f.controller.state
            f.controller.expireRecognition(checkNotNull(state.sessionId), checkNotNull(state.target))
            assertEquals(attempt + 1, f.controller.recognition.failureAttempts)
        }
        f.platform.unclaimedCallerAudio = false
        f.scheduler.advanceBy(4 * RESTART_MILLIS)
        val piece = checkNotNull(f.platform.session.callerAudioRequest()).chunk
        val sessions = f.platform.sessions.size
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        f.scheduler.advanceBy(4 * RESTART_MILLIS)

        assertEquals(firstPass, assertKeptForRetry(f).retainedTranscript)
        assertEquals(sessions, f.platform.sessions.size)
        val retained = checkNotNull(f.platform.audioBuffer!!.peekNext(followingBytes = 0))
        assertEquals(piece.chunkId, retained.chunkId)
        assertArrayEquals(piece.pcm, retained.pcm)
    }

    private fun livePieceKeepsAudioAfterTwoErrorsAndABlank(error: ConversationDictationFailure) {
        val f = recording(dictationSpeech(60))
        val first = dictationWords(5)
        f.platform.listener.onResult(first)
        repeat(2) {
            f.scheduler.advanceBy(4 * RESTART_MILLIS)
            assertTrue(f.controller.captureInProgress)
            if (error == ConversationDictationFailure.TimedOut) {
                val state = f.controller.state
                f.controller.expireRecognition(checkNotNull(state.sessionId), checkNotNull(state.target))
            } else {
                f.platform.session.providerNeedsSetup = false
                f.platform.listener.onError(error)
            }
        }
        f.scheduler.advanceBy(4 * RESTART_MILLIS)
        val piece = checkNotNull(f.platform.session.callerAudioRequest()).chunk
        val audio = piece.pcm.copyOf()
        val sessions = f.platform.sessions.size
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        f.scheduler.advanceBy(4 * RESTART_MILLIS)

        assertEquals(first, assertKeptForRetry(f).retainedTranscript)
        assertEquals(sessions, f.platform.sessions.size)
        val buffer = checkNotNull(f.platform.audioBuffer)
        val retained = checkNotNull(buffer.peekNext(followingBytes = 0))
        assertArrayEquals(audio, retained.pcm)
    }

    /** Failures of one piece do not use up the attempts of the next. */
    @Test
    fun everyPieceHasItsOwnAttempts() {
        val f = recording(dictationSpeech(60))
        finish(f)
        f.platform.listener.onResult("w100000 w100001")

        repeat(3) { piece ->
            repeat(2) {
                f.scheduler.advanceBy(RESTART_MILLIS)
                f.platform.listener.onError(ConversationDictationFailure.Unknown)
            }
            answerPieces(f, dictationWords(35, piece * 35))
        }

        assertDelivered(f, dictationWords(105))
    }

    /** A recording that fills the buffer, whose last part cannot be followed by another sample. */
    private fun tenMinutes(): Fixture {
        val f = recording(dictationSpeech(60))
        repeat(9) { capture(f, dictationSpeech(60)) }
        assertFalse("the buffer is full", f.platform.audioBuffer!!.append(ByteArray(2), 2, hasSpeech = true))
        return f
    }

    /** What a service hears in the three pieces of [minute]. */
    private fun pieces(minute: Int) = Array(3) { dictationWords(WORDS / 3, minute * WORDS + it * WORDS / 3) }

    /** Answers [minute] with two words and each of its pieces in full. The pieces take four minutes together. */
    private fun slowSecondHearing(
        f: Fixture,
        minute: Int,
    ) {
        slowAnswer(f, dictationWords(2, minute * WORDS))
        pieces(minute).forEach { slowAnswer(f, it) }
    }

    /** Lets the next request start, and answers it just before the shortest limit after Paste. */
    private fun slowAnswer(
        f: Fixture,
        text: String,
    ) {
        f.scheduler.advanceBy(RESTART_MILLIS)
        f.platform.listener.onReady()
        f.scheduler.advanceBy(SLOW_ANSWER_MILLIS)
        f.platform.listener.onResult(text)
    }

    private companion object {
        const val SLOW_ANSWER_MILLIS = 80_000L

        /** The words of one full minute. */
        const val WORDS = 105
    }
}
