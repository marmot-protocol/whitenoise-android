package dev.ipf.whitenoise.android.audio

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Speech service failures while White Noise's own microphone records. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationRecordingRetryTest : ConversationDictationControllerHarness() {
    /** Decodes faster than speech by default, so only the injected failures can delay the text. */
    private fun recording(speed: Double = 1.5) = ConversationDictationSimulatedRecording(this, SimulatedService(speed))

    /** Each request uses up one failure; the requests after them succeed. */
    private fun ConversationDictationSimulatedRecording.failNext(
        count: Int,
        failure: ConversationDictationFailure,
    ) = repeat(count) { service.failures += failure }

    /** A dead service must end the recording visibly, and one Retry later must still bring back every second. */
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

    /** Eighteen failures in nine minutes are harmless as long as text arrives between them. */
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

    /** The microphone is open during the wait, so the app must not show or treat it as stopped. */
    @Test
    fun waitingForTheServiceStillCountsAsListening() {
        val recording = recording()
        recording.start()
        recording.failNext(5, ConversationDictationFailure.RecognizerBusy)
        recording.record(WAITING_SECONDS)
        assertTrue(recording.state is ConversationDictationState.Listening)
        assertTrue(recording.controller.captureInProgress)
    }

    /** The foreground notification is posted again for every new state, so one wait may bring only one. */
    @Test
    fun oneWaitForTheServiceSetsAtMostOneNewState() {
        val recording = recording()
        recording.start()
        recording.failNext(6, ConversationDictationFailure.RecognizerBusy)
        var last = recording.state
        var waited = 0
        var changes = 0
        var longestWait = 0
        var mostChanges = 0
        repeat(OUTAGE_SECONDS) {
            val recognizers = recording.recognizers
            recording.record(1)
            val waiting = recording.controller.generation.activeId == null && recording.recognizers == recognizers
            waited = if (waiting) waited + 1 else 0
            val changed = recording.state != last
            changes = if (waiting) changes + (if (changed) 1 else 0) else 0
            last = recording.state
            longestWait = maxOf(longestWait, waited)
            mostChanges = maxOf(mostChanges, changes)
        }
        assertTrue("longest wait: $longestWait seconds", longestWait > 10)
        assertTrue("$mostChanges new states in one wait", mostChanges <= 1)
    }

    /** Paste used to be disabled between two attempts, although the recording could be finished at any time. */
    @Test
    fun pasteWhileWaitingForTheServiceFinishesAtOnce() {
        val recording = recording()
        recording.start()
        recording.failNext(5, ConversationDictationFailure.RecognizerBusy)
        recording.record(WAITING_SECONDS)
        assertTrue(recording.state is ConversationDictationState.Listening)
        assertTrue(recording.controller.completionActionsEnabled)
        recording.service.failures.clear()
        recording.controller.paste()
        recording.settle()
        assertEquals(ConversationDictationState.Idle, recording.state)
        assertEquals((0 until WAITING_SECONDS).toList(), recording.draftSeconds())
    }

    /** The card offers Cancel, Paste and Send also while the next attempt waits for a busy service. */
    @Test
    fun notificationKeepsItsActionsWhileWaitingForTheService() {
        val recording = recording()
        recording.start()
        recording.failNext(5, ConversationDictationFailure.RecognizerBusy)
        recording.record(WAITING_SECONDS)
        assertNull("an attempt runs", recording.controller.generation.activeId)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val card =
            buildConversationDictationNotification(context, recording.controller) { action, _ ->
                PendingIntent.getService(context, 0, Intent(action), PendingIntent.FLAG_IMMUTABLE)
            }
        val titles = card.actions.map { it.title.toString() }
        assertEquals(listOf(R.string.cancel, R.string.paste, R.string.send).map(context::getString), titles)
    }

    /** A retry timer that outlives Cancel would open the speech service for a recording that no longer exists. */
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

    /** With no request open, only the wait itself can notice the dead recorder; the words before it must survive. */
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

    /** Each unanswered start costs 30 seconds, so timeouts have a lower limit than quick errors. */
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

    /** A cold or restarting service may report a server error before it has recognized anything. */
    @Test
    fun serverErrorBeforeTheFirstTextIsRetriedWhileRecording() {
        val recording = recording()
        recording.start()
        recording.failNext(3, ConversationDictationFailure.ProviderUnavailable)
        recording.record(200)
        assertEquals(200, recording.recordedSeconds)
        assertTrue(recording.state !is ConversationDictationState.Failed)
        recording.controller.paste()
        recording.settle()
        assertEquals((0 until 200).toList(), recording.draftSeconds())
    }

    /** An old service may report a missing model this way, so these retries must not go on for ever. */
    @Test
    fun lastingServerErrorEndsAfterTheRetryLimitWithAllAudioKept() {
        val recording = recording()
        recording.start()
        recording.failNext(100, ConversationDictationFailure.ProviderUnavailable)
        recording.record(600)
        assertEquals(8, recording.requests)
        val failed = recording.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.ProviderUnavailable, failed.reason)
        assertTrue(recording.buffer.hasPending)
    }

    /** Retrying a missing language would let a person talk for a minute to a service that cannot understand them. */
    @Test
    fun serviceThatNeedsTheUserEndsTheRecordingAtOnce() {
        val service = SimulatedService(speed = 1.5, needsSetup = true)
        val recording = ConversationDictationSimulatedRecording(this, service)
        recording.start()
        recording.failNext(1, ConversationDictationFailure.ProviderUnavailable)
        recording.record(100)
        assertEquals(1, recording.requests)
        assertTrue(recording.state is ConversationDictationState.Failed)
        assertTrue(recording.buffer.hasPending)
    }

    /** Hearing of the broken pipe first must not hide a missing language behind another request. */
    @Test
    fun causeOfABrokenPipeDecidesInsteadOfTheBrokenPipe() {
        val service = SimulatedService(speed = 1.5, needsSetup = true, breaksPipeFirst = true)
        val recording = ConversationDictationSimulatedRecording(this, service)
        recording.start()
        recording.failNext(1, ConversationDictationFailure.ProviderUnavailable)
        recording.record(100)
        assertEquals(1, recording.requests)
        val failed = recording.state as ConversationDictationState.Failed
        assertEquals(ConversationDictationFailure.ProviderUnavailable, failed.reason)
        val captured = recording.recordedSeconds
        recording.controller.retry()
        recording.settle()
        assertEquals((0 until captured).toList(), recording.draftSeconds())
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

        /** The first request fails after a minute, and six failures are waited out in half a minute. */
        const val OUTAGE_SECONDS = 110
    }
}
