package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.ORDINARY_SILENCE_MILLIS
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Holds exact audio across blank results, recorder shutdown, and retryable disconnects. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationBlankRetryTest : ConversationDictationRecordedAudioHarness() {
    /** Late empty replies still count when the provider never reads the queued piece. */
    @Test
    fun lateBlanksBeforeClaimSpendThePendingPieceBudget() {
        for (mode in listOf(null) + ConversationDictationDeliveryMode.entries) {
            val f = recording(dictationSpeech(60))
            val buffer = checkNotNull(f.platform.audioBuffer)
            val first = dictationWords(5)
            if (mode != null) finish(f, mode)
            f.platform.unclaimedCallerAudio = true
            f.platform.listener.onResult(first)
            val piece = checkNotNull(buffer.peekNext(followingBytes = 0))
            assertTrue(f.controller.recognition.secondHearing.inProgress)
            assertTrue(piece.pcm.size < dictationSpeech(60).size)
            repeat(3) { attempt ->
                f.scheduler.advanceBy(4 * RESTART_MILLIS + ORDINARY_SILENCE_MILLIS)
                assertNull(f.platform.session.callerAudioRequest())
                assertNull(f.platform.session.callerAudioChunkId())
                f.platform.listener.onError(ConversationDictationFailure.NoMatch)
                if (attempt < 2) assertEquals(attempt + 1, f.controller.recognition.failureAttempts)
            }

            assertFalse(f.controller.captureInProgress)
            assertEquals(first, assertKeptForRetry(f).retainedTranscript)
            val retained = checkNotNull(buffer.peekNext(followingBytes = 0))
            assertEquals(piece.chunkId, retained.chunkId)
            assertArrayEquals(piece.pcm, retained.pcm)
        }
    }

    /** Coalescing would move the quietest fifth of the request into its speech and allow it to be discarded. */
    @Test
    fun quietSpeechAfterTheCapKeepsItsExactBoundaries() = assertQuietSpeechBoundaries(unreadSecondBlank = false)

    /** The second blank keeps those same limits even when the provider never finished reading. */
    @Test
    fun unreadRetryAfterTheCapKeepsExactQuietSpeechBoundaries() = assertQuietSpeechBoundaries(unreadSecondBlank = true)

    private fun assertQuietSpeechBoundaries(unreadSecondBlank: Boolean) {
        val quietlySpoken = dictationPcm(List(100) { 40 } + List(350) { 262 })
        val f = recording(dictationSpeech(60))
        capture(f, dictationSpeech(60))
        capture(f, quietlySpoken)
        assertTrue(f.platform.audioBuffer!!.sealCurrentIfAtLeast(2))
        capture(f, dictationPcm(List(150) { 262 }))
        f.platform.useRealFollowingAudioRetry = true
        finish(f, ConversationDictationDeliveryMode.SendOnFinish)
        repeat(2) { minute -> slowSecondHearing(f, minute) }

        repeat(3) { attempt ->
            f.scheduler.advanceBy(RESTART_MILLIS)
            val chunk = checkNotNull(f.platform.session.callerAudioRequest()).chunk
            assertArrayEquals(quietlySpoken, chunk.pcm)
            f.platform.session.callerAudioPipeDrained = !unreadSecondBlank || attempt != 1
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        }

        assertEquals(dictationWords(2 * WORDS_PER_MINUTE), assertKeptForRetry(f).retainedTranscript)
        f.controller.retry()
        f.scheduler.advanceBy(RESTART_MILLIS)
        assertArrayEquals(quietlySpoken, checkNotNull(f.platform.session.callerAudioRequest()).chunk.pcm)
    }

    /** Owning a split piece spends an attempt even when a short unbind wait precedes the disconnect. */
    @Test
    fun splitPieceDisconnectAfterShortSettleConsumesAnAttempt() {
        assertSplitDisconnectConsumesAnAttempt(requeued = false)
    }

    /** A terminal callback still spends an attempt if pipe closure already returned the request to the buffer. */
    @Test
    fun requeuedSplitPieceDisconnectAfterShortSettleConsumesAnAttempt() {
        assertSplitDisconnectConsumesAnAttempt(requeued = true)
    }

    private fun assertSplitDisconnectConsumesAnAttempt(requeued: Boolean) {
        val f = recording(dictationSpeech(60))
        finish(f)
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        f.scheduler.runDelay(PROVIDER_ENDED_TEARDOWN_SETTLE_MILLIS)
        val piece = checkNotNull(f.platform.session.callerAudioRequest()).chunk
        assertTrue(piece.pcm.size < dictationSpeech(60).size)

        if (requeued) {
            val session = f.platform.session
            session.onAudioRetry()
            session.callerAudioFeedComplete = false
            session.audioRequest = null
            assertNull(session.callerAudioRequest())
            assertEquals(piece.chunkId, session.callerAudioChunkId())
        }
        f.platform.listener.onError(ConversationDictationFailure.ProviderDisconnected)
        assertEquals(1, f.controller.recognition.failureAttempts)
        repeat(2) {
            f.scheduler.advanceBy(RESTART_MILLIS)
            val resumed = checkNotNull(f.platform.session.callerAudioRequest()).chunk
            assertEquals(piece.chunkId, resumed.chunkId)
            f.platform.listener.onReady()
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        }
        assertKeptForRetry(f)

        f.controller.retry()
        f.scheduler.advanceBy(RESTART_MILLIS)
        val retry = checkNotNull(f.platform.session.callerAudioRequest()).chunk
        assertEquals(piece.chunkId, retry.chunkId)
        assertArrayEquals(piece.pcm, retry.pcm)
    }

    /** The recorder can seal its audio before Android delivers the microphone failure. */
    @Test
    fun blankAfterRecorderSealsKeepsTheLoudSteadyPieceForRetry() {
        assertBlankKeepsLoudSteadyPiece(sealDuringBlank = false)
    }

    /** The recorder can close after the blank handler starts but before audio is acknowledged. */
    @Test
    fun blankWhileRecorderSealsKeepsTheLoudSteadyPieceForRetry() {
        assertBlankKeepsLoudSteadyPiece(sealDuringBlank = true)
    }

    private fun assertBlankKeepsLoudSteadyPiece(sealDuringBlank: Boolean) {
        val fan = dictationPcm(List(440) { FAN })
        val f = recording(dictationSpeech(16, voice = 6_000, room = FAN) + fan)
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        answerPieces(f, dictationWords(20))
        f.scheduler.advanceBy(RESTART_MILLIS)
        val piece = checkNotNull(f.platform.session.callerAudioRequest()).chunk
        assertTrue(piece.isSteadyNoise())
        assertTrue(conversationDictationPcm16Peak(piece.pcm) >= CALLER_AUDIO_SPEECH_PEAK)

        val seal = {
            f.platform.audioBuffer!!.finish()
            f.platform.callerAudioRecorderEnded = true
        }
        if (sealDuringBlank) {
            f.platform.onRecorderStateRead = {
                f.platform.onRecorderStateRead = {}
                seal()
            }
        } else {
            seal()
        }
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        f.scheduler.advanceBy(RESTART_MILLIS)
        val keptAfterBlank = checkNotNull(f.platform.session.callerAudioRequest()).chunk
        assertEquals("the first blank must keep this piece", piece.chunkId, keptAfterBlank.chunkId)
        f.platform.listener.onCallerAudioFailure(ConversationDictationCallerAudioFailure.Silenced) { true }
        assertEquals(dictationWords(20), assertKeptForRetry(f).retainedTranscript)

        f.controller.retry()
        f.scheduler.advanceBy(RESTART_MILLIS)
        val pending = checkNotNull(f.platform.session.callerAudioRequest()).chunk
        assertEquals(piece.chunkId, pending.chunkId)
        assertArrayEquals(piece.pcm, pending.pcm)
    }

    private companion object {
        const val FAN = 1_500
    }
}
