package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Registered gate for a manual dictation whose speaker says nothing for a while.
 *
 * Room noise that the provider finished without a word is let go while the microphone is open, so neither the
 * retry budget nor the audio limit can end the dictation. Audible speech is never let go.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationSilenceKeepsRecordingCoverageTest : ConversationDictationControllerHarness() {
    /** Three minutes of room noise in 15-second requests leave the dictation listening for the words after it. */
    @Test
    fun threeMinutesOfRoomNoiseLeaveTheDictationListening() {
        val buffer = ConversationDictationAudioChunkBuffer(1L, maxBufferedBytes = SMALL_BUFFER_BYTES)
        val f = recording(buffer, QUIET, seconds = CHUNK_SECONDS)

        repeat(12) { index ->
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            assertStillRecording("after ${(index + 1) * CHUNK_SECONDS} s", f)
            capture(f, if (index == 11) LOUD else QUIET, seconds = CHUNK_SECONDS)
            f.scheduler.advanceBy(RESTART_MILLIS)
        }
        finishWith(f, "after the pause")

        assertEquals("after the pause", f.drafts.getValue(key()).text)
        assertTrue(f.controller.state is ConversationDictationState.Idle)
    }

    /**
     * A provider that is fed live gets one-minute requests and needs 20 seconds to find no words in one. Two of
     * those together would pass a 90-second limit, which is what ended the dictation on the phone.
     */
    @Test
    fun aSlowProviderAndMinuteLongRequestsLeaveRoomForMoreRecording() {
        val f = recording(minuteRequests(), QUIET, seconds = MINUTE_SECONDS)

        repeat(4) { index ->
            capture(f, QUIET, seconds = PROVIDER_SECONDS)
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            assertStillRecording("after request ${index + 1}", f)
            capture(f, QUIET, seconds = MINUTE_SECONDS - PROVIDER_SECONDS)
            f.scheduler.advanceBy(RESTART_MILLIS)
        }
        f.controller.cancel()
    }

    /** A quieter room becoming louder still leaves the microphone open after the provider's blank retries. */
    @Test
    fun aChangeInQuietRoomNoiseKeepsRecordingAfterBlankRetries() {
        val buffer = minuteRequests()
        val f =
            recording(buffer) {
                capture(it, QUIET, seconds = CHUNK_SECONDS)
                capture(it, LOUDER_ROOM, seconds = MINUTE_SECONDS - CHUNK_SECONDS)
            }
        val request = checkNotNull(f.platform.session.callerAudioRequest())
        assertTrue(checkNotNull(conversationDictationVoice(request.chunk.pcm)).saysMoreThan(""))
        assertTrue(conversationDictationPcm16Peak(request.chunk.pcm) < CALLER_AUDIO_SPEECH_PEAK)

        repeat(2) { index ->
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            assertStillRecording("after blank ${index + 1}", f)
            assertFalse(f.controller.recognition.secondHearing.inProgress)
            f.scheduler.advanceBy(RESTART_MILLIS)
            assertEquals(request.chunk.chunkId, f.platform.session.callerAudioChunkId())
        }
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        assertStillRecording("after the last blank", f)
        assertFalse(buffer.hasPending)

        capture(f, LOUD, seconds = MINUTE_SECONDS)
        f.scheduler.advanceBy(RESTART_MILLIS)
        finishWith(f, "after the fan starts")

        assertEquals("after the fan starts", f.drafts.getValue(key()).text)
    }

    /** A fan and quiet speech can have a low peak without making the whole request safe to let go. */
    @Test
    fun quietSpeechOverAChangeInRoomNoiseIsKeptAfterBlankRetries() {
        val buffer = minuteRequests()
        val f =
            recording(buffer) {
                capture(it, QUIET, seconds = CHUNK_SECONDS)
                capture(it, SOFTER_FAN, seconds = MINUTE_SECONDS - CHUNK_SECONDS - QUIET_SPEECH_SECONDS)
                val speech = dictationSpeech(QUIET_SPEECH_SECONDS, voice = QUIET_VOICE, room = SOFTER_FAN)
                assertTrue(buffer.append(speech, speech.size, hasSpeech = true))
            }
        val request = checkNotNull(f.platform.session.callerAudioRequest())
        assertTrue(checkNotNull(conversationDictationVoice(request.chunk.pcm)).saysMoreThan(""))
        assertTrue(conversationDictationPcm16Peak(request.chunk.pcm) < CALLER_AUDIO_SPEECH_PEAK)

        repeat(2) { index ->
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            assertStillRecording("after blank ${index + 1}", f)
            assertFalse(f.controller.recognition.secondHearing.inProgress)
            f.scheduler.advanceBy(RESTART_MILLIS)
            assertEquals(request.chunk.chunkId, f.platform.session.callerAudioChunkId())
        }
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)

        assertTrue("the missed speech needs a visible failure", f.controller.state is ConversationDictationState.Failed)
        assertTrue(buffer.hasPending)
        assertTrue(f.controller.canRetryRetainedAudio)
    }

    /** Audible speech without a result is tried again and then kept with a visible failure, never let go. */
    @Test
    fun audibleSpeechWithoutAResultIsKept() {
        val buffer = ConversationDictationAudioChunkBuffer(1L)
        val f = recording(buffer, LOUD, seconds = CHUNK_SECONDS)

        repeat(3) {
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            f.scheduler.advanceBy(RESTART_MILLIS)
        }

        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertTrue(buffer.hasPending)
        assertTrue(f.controller.canRetryRetainedAudio)
    }

    /** The end of a dictation may be a quiet word, so Paste keeps it with a visible failure. */
    @Test
    fun aQuietEndingIsKeptAfterPaste() {
        val buffer = ConversationDictationAudioChunkBuffer(1L)
        val f = recording(buffer, QUIET, seconds = CHUNK_SECONDS)
        f.controller.paste()

        repeat(3) {
            f.platform.listener.onError(ConversationDictationFailure.NoMatch)
            f.scheduler.advanceBy(RESTART_MILLIS)
        }

        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertTrue(buffer.hasPending)
    }

    /** Quiet audio after recognized words is heard once more together with them before it is let go. */
    @Test
    fun quietAudioAfterWordsIsReplayedWithThemOnce() {
        val buffer = ConversationDictationAudioChunkBuffer(1L)
        val f = recording(buffer, LOUD, seconds = CHUNK_SECONDS)
        f.platform.listener.onResult("first words")
        capture(f, QUIET, seconds = CHUNK_SECONDS)
        f.scheduler.advanceBy(RESTART_MILLIS)

        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        f.scheduler.advanceBy(RESTART_MILLIS)
        val replay = checkNotNull(f.platform.session.callerAudioRequest())
        assertEquals(1, replay.replayParts.size)
        f.platform.listener.onError(ConversationDictationFailure.NoMatch)
        assertStillRecording("after the replay", f)
        capture(f, LOUD, seconds = CHUNK_SECONDS)
        f.scheduler.advanceBy(RESTART_MILLIS)
        finishWith(f, "last words")

        assertEquals("first words last words", f.drafts.getValue(key()).text)
    }

    /**
     * After the provider noticed the pause, it may need longer than the usual 20 seconds for a minute of audio
     * while the microphone keeps recording. The dictation keeps the limit that began when the provider was ready.
     */
    @Test
    fun aProviderWorkingThroughAPauseGetsTheLongLimitWhileRecording() {
        val f = recording(ConversationDictationAudioChunkBuffer(1L), QUIET, seconds = CHUNK_SECONDS)
        f.platform.listener.onEndOfSpeech()

        f.scheduler.advanceBy(380_000L)
        assertTrue(f.controller.state is ConversationDictationState.Processing)
        f.scheduler.advanceBy(11_000L)

        assertFalse(f.controller.state is ConversationDictationState.Processing)
    }

    /** Starts a dictation whose first [seconds] of microphone audio have peak [level]. */
    private fun recording(
        buffer: ConversationDictationAudioChunkBuffer,
        level: Int,
        seconds: Int,
    ): Fixture = recording(buffer) { capture(it, level, seconds) }

    /** Loads the first request before the recognizer starts so the fixture claims the complete audio. */
    private fun recording(
        buffer: ConversationDictationAudioChunkBuffer,
        captureInitial: (Fixture) -> Unit,
    ): Fixture {
        val f = fixture(draft = TextFieldValue(""))
        f.platform.audioBuffer = buffer
        f.platform.pendingCallerAudio = true
        f.platform.useRealAudioSettlements = true
        captureInitial(f)
        assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue("")))
        f.platform.listener.onReady()
        return f
    }

    /** Uses the same minute-long request and limited capacity in the pause and changing-noise tests. */
    private fun minuteRequests() =
        ConversationDictationAudioChunkBuffer(
            sessionId = 1L,
            chunkBytes = MINUTE_SECONDS * BYTES_PER_SECOND,
            requestBytes = MINUTE_SECONDS * BYTES_PER_SECOND,
            retainAnchor = false,
            maxBufferedBytes = SMALL_BUFFER_BYTES,
        )

    /** Records [seconds] of PCM with peak [level]; a refused read is what ends a real recording. */
    private fun capture(
        f: Fixture,
        level: Int,
        seconds: Int,
    ) {
        val second = ShortArray(BYTES_PER_SECOND / 2) { level.toShort() }
        val pcm = ByteArray(BYTES_PER_SECOND)
        conversationDictationEncodePcm16(second, second.size, pcm)
        repeat(seconds) {
            assertTrue("the audio limit was reached", f.platform.audioBuffer!!.append(pcm, pcm.size, hasSpeech = true))
        }
    }

    /** The microphone session is still open and nothing failed. */
    private fun assertStillRecording(
        moment: String,
        f: Fixture,
    ) {
        assertFalse(moment, f.controller.state is ConversationDictationState.Failed)
        assertFalse(moment, f.controller.state is ConversationDictationState.Idle)
        assertTrue(moment, f.controller.captureInProgress)
    }

    /** Taps Paste and lets the provider recognize [words] in the last request. */
    private fun finishWith(
        f: Fixture,
        words: String,
    ) {
        f.controller.paste()
        f.platform.listener.onResult(words)
    }

    private companion object {
        const val BYTES_PER_SECOND = 32_000
        const val CHUNK_SECONDS = 15
        const val MINUTE_SECONDS = 60

        /** Small enough to fill up within a test that keeps its quiet audio. */
        const val SMALL_BUFFER_BYTES = 90 * BYTES_PER_SECOND
        const val PROVIDER_SECONDS = 20
        const val RESTART_MILLIS = 500L

        /** Peak 0.0024 of full scale, the room noise measured on the test device. */
        const val QUIET = 80
        const val LOUDER_ROOM = 400
        const val SOFTER_FAN = 315
        const val QUIET_VOICE = 580
        const val QUIET_SPEECH_SECONDS = 10

        /** Peak 0.09 of full scale, ordinary speech. */
        const val LOUD = 3_000
    }
}
