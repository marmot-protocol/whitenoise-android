package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Limits for a service that is slow to load its model or to decode a long request. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationAnswerLimitsTest : ConversationDictationControllerHarness() {
    /** A fixed limit would cut off a slow service on a full minute; an unlimited one would hang on a silent service. */
    @Test
    fun answerLimitGrowsWithTheAudioOfOneRequest() {
        assertEquals(90_000L, callerAudioAnswerLimitMillis(0L))
        assertEquals(90_000L, callerAudioAnswerLimitMillis(12_000L))
        assertEquals(180_000L, callerAudioAnswerLimitMillis(30_000L))
        assertEquals(330_000L, callerAudioAnswerLimitMillis(60_000L))
        assertEquals(330_000L, callerAudioAnswerLimitMillis(600_000L))
    }

    /** A cold model needs longer than the ten seconds that a provider with its own microphone gets. */
    @Test
    fun slowModelLoadDoesNotEndTheRecording() {
        val service = SimulatedService(speed = 1.0, readyDelayMillis = 25_000L)
        val recording = ConversationDictationSimulatedRecording(this, service)
        recording.start()
        recording.record(120)
        assertEquals(120, recording.recordedSeconds)
        recording.controller.paste()
        recording.settle()
        assertEquals((0 until 120).toList(), recording.draftSeconds())
    }

    /** Nothing is recorded while such a provider starts, so a longer wait would silently lose the first words. */
    @Test
    fun providerMicrophoneKeepsItsTenSecondStartLimit() {
        val f = fixture(draft = TextFieldValue(""))
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.scheduler.advanceBy(10_000L)
        val failed = f.controller.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.TimedOut, failed.reason)
    }

    /** Before Paste, a ready service that says nothing at all is asked again instead of blocking the queue forever. */
    @Test
    fun readyServiceThatNeverAnswersIsReplacedWhileRecording() {
        val service = SimulatedService(speed = 1.0)
        val recording = ConversationDictationSimulatedRecording(this, service)
        recording.start()
        recording.record(5)
        service.hangs = true
        recording.record(380)
        assertEquals(1, recording.recognizers)
        recording.record(15)
        assertEquals(2, recording.recognizers)
        service.hangs = false
        recording.record(94)
        assertTrue(recording.state !is ConversationDictationState.Failed)
        recording.controller.paste()
        recording.settle()
        assertEquals((0 until 494).toList(), recording.draftSeconds())
    }

    /** The end of speech is no answer. A ready service gets neither more nor less time while recording goes on. */
    @Test
    fun endOfSpeechWithoutAResultKeepsTheAnswerLimit() {
        for (secondsBefore in listOf(5, 200)) {
            val service = SimulatedService(speed = 1.0)
            val recording = ConversationDictationSimulatedRecording(this, service)
            recording.start()
            recording.record(5)
            service.hangs = true
            recording.record(secondsBefore)
            recording.endOfSpeech()
            recording.record(380 - secondsBefore)
            assertEquals("after $secondsBefore s", 1, recording.recognizers)
            recording.record(15)
            assertEquals("after $secondsBefore s", 2, recording.recognizers)
        }
    }

    /**
     * Readiness may come late, or only with the text, while the service already works on the audio. This holds for a
     * service that gets its audio at once, which the verified offline one does not.
     */
    @Test
    fun serviceThatAlreadyReadsTheAudioMayReportReadinessLate() {
        val service = SimulatedService(speed = 1.0, readyDelayMillis = 100_000L, readsBeforeReady = true)
        val recording = ConversationDictationSimulatedRecording(this, service)
        recording.start()
        recording.record(110)
        assertEquals(1, recording.recognizers)
        assertEquals(110, recording.recordedSeconds)
        recording.controller.paste()
        recording.settle()
        assertEquals((0 until 110).toList(), recording.draftSeconds())
    }

    /** Readiness is no progress for a service that was already at work, so it does not get its time a second time. */
    @Test
    fun lateReadinessDoesNotRenewTheAnswerLimit() {
        val service = SimulatedService(speed = 0.01, readyDelayMillis = 400_000L, readsBeforeReady = true)
        val recording = ConversationDictationSimulatedRecording(this, service)
        recording.start()
        recording.record(415)
        assertEquals(1, recording.recognizers)
        recording.record(10)
        assertEquals(2, recording.recognizers)
        assertEquals(425, recording.recordedSeconds)
    }

    /** The verified offline service gets audio only when it is ready, so a late one is asked again without loss. */
    @Test
    fun serviceThatWaitsForReadinessIsAskedAgainWhenItComesLate() {
        val service = SimulatedService(speed = 1.0, readyDelayMillis = 100_000L)
        val recording = ConversationDictationSimulatedRecording(this, service)
        recording.start()
        recording.record(35)
        assertEquals(2, recording.recognizers)
        service.readyDelayMillis = 0L
        recording.record(75)
        assertEquals(110, recording.recordedSeconds)
        recording.controller.paste()
        recording.settle()
        assertEquals((0 until 110).toList(), recording.draftSeconds())
    }

    /** Each recognized segment starts a new limit; a failed attempt does not. */
    @Test
    fun finishLimitIsRenewedOnlyByRecognizedAudio() {
        val service = SimulatedService(speed = 0.2)
        val recording = ConversationDictationSimulatedRecording(this, service)
        recording.start()
        recording.record(180)
        recording.controller.paste()
        val scheduler = recording.fixture.scheduler
        val limit = callerAudioAnswerLimitMillis(60_000L)
        assertEquals(1, scheduler.liveTaskCount(limit))
        recording.settle()
        assertEquals((0 until 180).toList(), recording.draftSeconds())

        val broken = ConversationDictationSimulatedRecording(this, SimulatedService(speed = 1.5))
        broken.start()
        broken.record(50)
        broken.controller.paste()
        val drains = broken.fixture.scheduler.scheduledTaskCount(callerAudioAnswerLimitMillis(50_000L))
        repeat(20) { broken.service.failures += ConversationDictationFailure.Network }
        broken.settle()
        assertTrue(broken.state is ConversationDictationState.Failed)
        assertEquals(drains, broken.fixture.scheduler.scheduledTaskCount(callerAudioAnswerLimitMillis(50_000L)))
        assertTrue(broken.buffer.hasPending)
    }
}
