package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A long dictation keeps every recorded second, however slow, busy or unreliable the speech service is. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationSlowRecognizerCoverageTest : ConversationDictationControllerHarness() {
    /** Two and ten minutes of speech arrive in the draft complete and in order at every decode speed. */
    @Test
    fun longRecordingsKeepEverySecondAtEveryDecodeSpeed() {
        for (seconds in listOf(120, 600)) {
            for (speed in listOf(0.2, 0.5, 1.0, 1.5)) {
                val case = "$seconds s at $speed"
                val recording = ConversationDictationSimulatedRecording(this, SimulatedService(speed))
                recording.start()
                recording.record(seconds)
                assertEquals(case, seconds, recording.recordedSeconds)
                recording.controller.paste()
                recording.settle()
                assertEquals(case, ConversationDictationState.Idle, recording.state)
                assertEquals(case, (0 until seconds).toList(), recording.draftSeconds())
                assertEquals(case, 0, recording.buffer.bufferedBytes)
            }
        }
    }

    /** A recording that outgrows the buffer stops visibly, and Retry recognizes everything it holds. */
    @Test
    fun recordingBeyondTheBufferStopsVisiblyAndRetryFinishesIt() {
        val recording = ConversationDictationSimulatedRecording(this, SimulatedService(speed = 0.2))
        recording.start()
        recording.record(1_800)
        val captured = recording.recordedSeconds
        assertTrue("stopped after $captured s", captured in 600..1_000)
        assertEquals(MAX_DICTATION_BUFFER_BYTES, recording.mostBufferedBytes)
        assertTrue(recording.state is ConversationDictationState.Failed)
        assertTrue(recording.buffer.hasPending)
        recording.controller.retry()
        recording.settle()
        assertEquals(ConversationDictationState.Idle, recording.state)
        assertEquals((0 until captured).toList(), recording.draftSeconds())
    }

    /** Every kind of short outage during the recording is bridged without losing or repeating a second. */
    @Test
    fun shortOutagesDuringRecordingLoseNothing() {
        val outages =
            listOf(
                ConversationDictationFailure.RecognizerBusy,
                ConversationDictationFailure.Network,
                ConversationDictationFailure.Unknown,
                ConversationDictationFailure.ProviderDisconnected,
            )
        outages.forEach { outage ->
            val service = SimulatedService(speed = 1.0)
            val recording = ConversationDictationSimulatedRecording(this, service)
            recording.start()
            // Two failures in a row on each of the first requests, more in all than one budget allows.
            repeat(5) {
                service.failures += listOf(outage, outage)
                recording.record(120)
            }
            assertEquals(outage.name, 600, recording.recordedSeconds)
            recording.controller.paste()
            recording.settle()
            assertEquals(outage.name, ConversationDictationState.Idle, recording.state)
            assertEquals(outage.name, (0 until 600).toList(), recording.draftSeconds())
        }
    }

    /** A service that stops answering ends the finish in bounded time, and its audio stays for Retry. */
    @Test
    fun serviceThatHangsWhileFinishingEndsWithAllAudioKept() {
        val service = SimulatedService(speed = 1.0)
        val recording = ConversationDictationSimulatedRecording(this, service)
        recording.start()
        recording.record(300)
        recording.controller.paste()
        service.hangs = true
        val pastedAt = recording.fixture.scheduler.now()
        recording.settle(maxHours = 1)
        assertTrue(recording.fixture.scheduler.now() - pastedAt <= 400_000L)
        assertTrue(recording.state is ConversationDictationState.Failed)
        service.hangs = false
        recording.controller.retry()
        recording.settle()
        assertEquals((0 until 300).toList(), recording.draftSeconds())
    }
}
