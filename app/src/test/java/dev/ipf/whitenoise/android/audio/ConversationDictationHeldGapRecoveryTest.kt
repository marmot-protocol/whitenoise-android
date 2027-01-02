package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Checks that open capture does not postpone Retry for an earlier gap. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationHeldGapRecoveryTest : ConversationDictationRecordedAudioHarness() {
    /** New microphone audio that has not formed a request must stay available when an earlier gap needs Retry. */
    @Test
    fun anUnsealedTailDoesNotDelayRetryForAnEmptyOpeningGap() {
        val f = recording(dictationSpeech(60))
        val shared = "start the morning meeting right now"
        val firstPass = "$shared before lunch"
        val secondPiece = "$shared with the revised agenda"
        val lastPiece = "bring the printed copies for the whole team"
        val tail = dictationSpeech(1)
        capture(f, tail)
        f.platform.listener.onResult(firstPass)
        f.scheduler.advanceBy(RESTART_MILLIS)
        val opening = checkNotNull(f.platform.session.callerAudioRequest()).chunk
        val openingPcm = opening.pcm.copyOf()
        assertTrue(f.controller.captureInProgress)

        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        answerPieces(f, null, null, secondPiece, lastPiece)

        val recovered = checkNotNull(assertKeptForRetry(f).retainedTranscript)
        assertFalse(f.controller.captureInProgress)
        assertTrue(conversationDictationKeepsWords(recovered, firstPass))
        assertTrue(conversationDictationKeepsWords(recovered, "$secondPiece $lastPiece"))
        assertEquals(openingPcm.size + tail.size, f.platform.audioBuffer!!.bufferedBytes)

        // The fake microphone closes via callback. Seal the bytes that a real recorder seals as it closes.
        f.platform.audioBuffer!!.finish()
        f.controller.retry()
        f.scheduler.advanceBy(RESTART_MILLIS)
        val retried = checkNotNull(f.platform.session.callerAudioRequest()).chunk
        assertEquals(opening.chunkId, retried.chunkId)
        assertArrayEquals(openingPcm, retried.pcm)
        f.platform.listener.onResult("Check that the sound is on.")
        f.scheduler.advanceBy(RESTART_MILLIS)
        assertArrayEquals(tail, checkNotNull(f.platform.session.callerAudioRequest()).chunk.pcm)
    }
}
