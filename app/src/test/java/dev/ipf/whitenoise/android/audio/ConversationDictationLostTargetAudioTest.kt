package dev.ipf.whitenoise.android.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A reply that disappears during a long dictation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationLostTargetAudioTest : ConversationDictationControllerHarness() {
    @Test
    fun audioRecordedForAGoneReplyStaysAndRetryWritesItIntoTheDraft() {
        var replyAvailable = true
        val recording =
            ConversationDictationSimulatedRecording(
                harness = this,
                service = SimulatedService(speed = 0.5),
                replyAvailable = { replyAvailable },
            )
        recording.start(REPLY_MESSAGE_ID)
        recording.record(300)
        recording.controller.paste()
        replyAvailable = false
        recording.settle()
        assertTrue(recording.state is ConversationDictationState.Failed)
        assertTrue(recording.buffer.hasPending)
        val savedBefore = recording.draftSeconds()
        assertTrue(savedBefore.isNotEmpty())
        recording.controller.retry()
        recording.settle()
        assertEquals((0 until 300).toList(), recording.draftSeconds())
        assertEquals(ConversationDictationState.Idle, recording.state)
        assertEquals(0, recording.buffer.bufferedBytes)
    }
}
