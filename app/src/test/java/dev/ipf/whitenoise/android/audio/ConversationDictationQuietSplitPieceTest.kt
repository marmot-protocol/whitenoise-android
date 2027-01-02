package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercises a quiet spoken passage while recording, after Paste or Send, and on Retry. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationQuietSplitPieceTest : ConversationDictationRecordedAudioHarness() {
    /** The quiet passage spans both cut windows so its peak stays below the live-speech threshold. */
    @Test
    fun veryQuietSpeechInALiveMiddlePieceStaysAvailableAfterThreeBlanks() {
        val f = recordingWithQuietMiddlePiece()
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        answerPieces(f, dictationWords(35))

        f.scheduler.advanceBy(RESTART_MILLIS)
        val piece = checkNotNull(f.platform.session.callerAudioRequest()).chunk
        assertTrue(f.controller.captureInProgress)
        assertTrue(conversationDictationPcm16Peak(piece.pcm) < CALLER_AUDIO_SPEECH_PEAK)
        val quietPeak = conversationDictationPcm16Peak(piece.pcm)
        assertTrue(conversationDictationIsRoomNoise(quietPeak, f.controller.recognition.voiceLevel))
        assertFalse(piece.isSteadyNoise())
        assertFalse(conversationDictationIsSteadyNoiseChange(piece.pcm))
        assertTrue(checkNotNull(conversationDictationVoice(piece.pcm)).saysMoreThan(""))
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        blankAttemptsForPiece(f, piece, 2)

        assertEquals(dictationWords(35), assertKeptForRetry(f).retainedTranscript)
        assertFalse(f.controller.captureInProgress)
        f.platform.audioBuffer!!.finish()
        f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
        blankAttemptsForPiece(f, piece, 3)

        assertEquals(dictationWords(35), assertKeptForRetry(f).retainedTranscript)
        f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
        answerPieces(f, dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
    }

    /** Paste during the middle piece keeps the remaining audio when the provider finds no words. */
    @Test
    fun pasteKeepsTheQuietMiddlePieceAfterThreeBlanks() {
        finishWithQuietMiddlePiece(ConversationDictationDeliveryMode.PasteIntoDraft)
    }

    /** Send during the middle piece waits for a complete draft when the provider finds no words. */
    @Test
    fun sendKeepsTheQuietMiddlePieceAfterThreeBlanks() {
        finishWithQuietMiddlePiece(ConversationDictationDeliveryMode.SendOnFinish)
    }

    /** A delivery action between attempts cannot turn quiet speech into a silent piece. */
    private fun finishWithQuietMiddlePiece(mode: ConversationDictationDeliveryMode) {
        val f = recordingWithQuietMiddlePiece()
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        answerPieces(f, dictationWords(35))

        f.scheduler.advanceBy(RESTART_MILLIS)
        val piece = checkNotNull(f.platform.session.callerAudioRequest()).chunk
        val peak = conversationDictationPcm16Peak(piece.pcm)
        assertTrue(conversationDictationIsRoomNoise(peak, f.controller.recognition.voiceLevel))
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        finish(f, mode)
        blankAttemptsForPiece(f, piece, 2)

        assertEquals(dictationWords(35), assertKeptForRetry(f).retainedTranscript)
        f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
        answerPieces(f, dictationWords(35, 35), dictationWords(35, 70))

        assertDelivered(f, dictationWords(105))
    }

    /** The outer passages are twelve times louder than the quiet speech in the middle piece. */
    private fun recordingWithQuietMiddlePiece(): Fixture {
        val loud = dictationSpeech(16, voice = 6_000)
        val quiet = dictationSpeech(28, voice = 500)
        return recording(loud + quiet + loud)
    }

    /** Each blank answer must come from the same fully fed PCM with the same chunk identity. */
    private fun blankAttemptsForPiece(
        f: Fixture,
        piece: ConversationDictationAudioChunk,
        attempts: Int,
    ) {
        repeat(attempts) {
            f.scheduler.advanceBy(RESTART_MILLIS)
            val retry = checkNotNull(f.platform.session.callerAudioRequest()).chunk
            assertEquals(piece.chunkId, retry.chunkId)
            assertArrayEquals(piece.pcm, retry.pcm)
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        }
    }
}
