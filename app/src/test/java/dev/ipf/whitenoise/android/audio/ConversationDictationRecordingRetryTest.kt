package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Speech service failures while White Noise's own microphone records. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationRecordingRetryTest : ConversationDictationControllerHarness() {
    private fun recording(speed: Double = 1.5) = ConversationDictationSimulatedRecording(this, SimulatedService(speed))

    private fun ConversationDictationSimulatedRecording.failNext(
        count: Int,
        failure: ConversationDictationFailure,
    ) = repeat(count) { service.failures += failure }

    @Test
    fun lastingOutageEndsAfterTheRetryLimitWithAllAudioKept() {
        val recording = recording()
        recording.start()
        recording.failNext(100, ConversationDictationFailure.RecognizerBusy)
        recording.record(600)
        // One request and seven retries, which wait about a minute in all.
        assertEquals(8, recording.requests)
        assertTrue(recording.recordedSeconds in 110..150)
        val failed = recording.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.RecognizerBusy, failed.reason)
        recording.service.failures.clear()
        val captured = recording.recordedSeconds
        recording.controller.retry()
        recording.settle()
        assertEquals((0 until captured).toList(), recording.draftSeconds())
    }

    @Test
    fun recognizedAudioStartsANewRetryBudget() {
        val recording = recording()
        recording.start()
        repeat(3) {
            recording.failNext(6, ConversationDictationFailure.Network)
            recording.record(180)
        }
        assertEquals(540, recording.recordedSeconds)
        assertTrue(recording.state !is ConversationDictationState.Failed)
        recording.controller.paste()
        recording.settle()
        assertEquals((0 until 540).toList(), recording.draftSeconds())
    }

    @Test
    fun waitingForTheServiceStillCountsAsListening() {
        val recording = recording()
        recording.start()
        recording.failNext(5, ConversationDictationFailure.RecognizerBusy)
        recording.record(WAITING_SECONDS)
        assertTrue(recording.state is ConversationDictationState.Listening)
        assertTrue(recording.controller.captureInProgress)
    }

    @Test
    fun pasteWhileWaitingForTheServiceFinishesAtOnce() {
        val recording = recording()
        recording.start()
        recording.failNext(5, ConversationDictationFailure.RecognizerBusy)
        recording.record(WAITING_SECONDS)
        assertTrue(recording.state is ConversationDictationState.Listening)
        recording.service.failures.clear()
        recording.controller.paste()
        recording.settle()
        assertEquals(ConversationDictationState.Idle, recording.state)
        assertEquals((0 until WAITING_SECONDS).toList(), recording.draftSeconds())
    }

    @Test
    fun discardWhileWaitingForTheServiceStartsNothingAgain() {
        val recording = recording()
        recording.start()
        recording.failNext(5, ConversationDictationFailure.RecognizerBusy)
        recording.record(WAITING_SECONDS)
        val requests = recording.requests
        recording.controller.cancelSession()
        repeat(60) { recording.step() }
        assertEquals(ConversationDictationState.Idle, recording.state)
        assertEquals(requests, recording.requests)
    }

    @Test
    fun recorderThatDiesWhileWaitingEndsTheTakeWithoutAnotherMicrophone() {
        val recording = recording()
        recording.start()
        recording.record(100)
        recording.failNext(6, ConversationDictationFailure.RecognizerBusy)
        recording.record(80)
        assertTrue(recording.state is ConversationDictationState.Listening)
        recording.recorderEnded = true
        recording.buffer.finish()
        recording.service.failures.clear()
        recording.record(300)
        val captured = recording.recordedSeconds
        assertEquals(180, captured)
        // Everything it heard is recognized; with nothing left to send, the missing recorder is reported.
        val state = recording.state
        assertTrue("$state", state is ConversationDictationState.Idle || state is ConversationDictationState.Failed)
        assertEquals((0 until captured).toList(), recording.draftSeconds())
    }

    @Test
    fun serviceThatNeverBecomesReadyIsAskedThreeTimes() {
        val recording = recording()
        recording.service.hangs = true
        recording.start()
        recording.record(600)
        val failed = recording.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.TimedOut, failed.reason)
        assertEquals(3, recording.fixture.scheduler.scheduledTaskCount(CALLER_AUDIO_START_TIMEOUT_MILLIS))
        assertTrue(recording.recordedSeconds in 90..110)
        assertTrue(recording.buffer.hasPending)
    }

    @Test
    fun serverErrorIsRetriedOnlyOnceTheServiceHasAnswered() {
        val first = recording()
        first.start()
        first.failNext(1, ConversationDictationFailure.ProviderUnavailable)
        first.record(70)
        assertTrue(first.state is ConversationDictationState.Failed)

        val later = recording()
        later.start()
        later.record(110)
        later.failNext(1, ConversationDictationFailure.ProviderUnavailable)
        later.record(90)
        assertTrue(later.state !is ConversationDictationState.Failed)
        later.controller.paste()
        later.settle()
        assertEquals((0 until 200).toList(), later.draftSeconds())
    }

    /** A provider that records for itself has lost what was said, so its errors end the take as before. */
    @Test
    fun providerMicrophoneSessionStillEndsOnTheFirstBusyError() {
        val f = fixture(draft = TextFieldValue(""))
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.platform.listener.onReady()
        f.platform.listener.onError(ConversationDictationFailure.RecognizerBusy)
        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertEquals(1, f.platform.sessions.size)
    }

    private companion object {
        /** The one-minute segment failed several times by now and the next try is still seconds away. */
        const val WAITING_SECONDS = 69
    }
}
