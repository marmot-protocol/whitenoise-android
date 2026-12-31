package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What outside events do to a dictation that waits for its speech service, or that still finishes a long recording. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationWaitingServiceLifecycleTest : ConversationDictationControllerHarness() {
    /** Records while the service is busy, so the next request waits for its time. */
    private fun waiting(): ConversationDictationSimulatedRecording {
        val recording = ConversationDictationSimulatedRecording(this, SimulatedService(speed = 1.5))
        recording.start()
        repeat(5) { recording.service.failures += ConversationDictationFailure.RecognizerBusy }
        recording.record(WAITING_SECONDS)
        assertTrue(recording.state is ConversationDictationState.Listening)
        assertTrue(recording.buffer.hasPending)
        recording.service.failures.clear()
        return recording
    }

    /** A slow service that still has minutes of audio to go after Paste. */
    private fun finishing(): ConversationDictationSimulatedRecording {
        val recording = ConversationDictationSimulatedRecording(this, SimulatedService(speed = 0.5))
        recording.start()
        recording.record(FINISHING_SECONDS)
        recording.controller.paste()
        repeat(150) { recording.step() }
        assertFalse(recording.state is ConversationDictationState.Failed)
        assertTrue(recording.buffer.hasPending)
        return recording
    }

    /** Lets the service catch up and expects each of the first [seconds] seconds exactly once in the draft. */
    private fun ConversationDictationSimulatedRecording.finishWith(seconds: Int) {
        settle()
        assertEquals(ConversationDictationState.Idle, state)
        assertEquals((0 until seconds).toList(), draftSeconds())
    }

    /** Expects a visible failure that kept its audio, and then the whole recording after a single Retry. */
    private fun ConversationDictationSimulatedRecording.retryRecovers(seconds: Int) {
        assertTrue(state is ConversationDictationState.Failed)
        assertTrue(buffer.hasPending)
        controller.retry()
        finishWith(seconds)
    }

    /** Sign-out and the wipe of the account both end here. */
    @Test
    fun signingOutEndsBothAndWipesTheAudio() {
        listOf(waiting(), finishing()).forEach { recording ->
            val requests = recording.requests
            recording.controller.onAccountUnavailable(ACCOUNT)
            repeat(600) { recording.step() }
            assertEquals(ConversationDictationState.Idle, recording.state)
            assertEquals(requests, recording.requests)
            assertFalse(recording.controller.captureInProgress)
            assertEquals(0, recording.buffer.bufferedBytes)
        }
    }

    /** Cleanup for one account must not stop or wipe a recording that belongs to another. */
    @Test
    fun signingOutOrWipingAnotherAccountChangesNothing() {
        waiting().run {
            controller.onAccountUnavailable(OTHER_ACCOUNT)
            controller.paste()
            finishWith(WAITING_SECONDS)
        }
        finishing().run {
            controller.onAccountUnavailable(OTHER_ACCOUNT)
            finishWith(FINISHING_SECONDS)
        }
    }

    /** The foreground service keeps the microphone, so a person may switch apps while a slow service works. */
    @Test
    fun leavingTheAppChangesNothingWhileTheServiceHoldsTheRecording() {
        waiting().run {
            controller.onAppBackgrounded()
            controller.onTaskRemoved()
            assertTrue(state is ConversationDictationState.Listening)
            controller.paste()
            finishWith(WAITING_SECONDS)
        }
        finishing().run {
            controller.onAppBackgrounded()
            controller.onTaskRemoved()
            finishWith(FINISHING_SECONDS)
        }
    }

    /** App Lock closes the microphone but must neither drop the speech nor undo a Paste that was already tapped. */
    @Test
    fun appLockEndsAWaitingRecordingWithItsAudioAndLetsPasteFinish() {
        waiting().run {
            controller.onAppLocked()
            retryRecovers(WAITING_SECONDS)
        }
        finishing().run {
            controller.onAppLocked()
            finishWith(FINISHING_SECONDS)
        }
    }

    /** Android may stop the service at any time. That ends the microphone access, not the claim to the audio. */
    @Test
    fun losingTheForegroundServiceKeepsAllAudioForRetry() {
        listOf(waiting() to WAITING_SECONDS, finishing() to FINISHING_SECONDS).forEach { (recording, seconds) ->
            recording.controller.onDurableServiceDestroyed(
                requireNotNull(recording.controller.notificationSessionToken),
            )
            recording.retryRecovers(seconds)
        }
    }

    private companion object {
        const val WAITING_SECONDS = 69
        const val FINISHING_SECONDS = 300
    }
}
