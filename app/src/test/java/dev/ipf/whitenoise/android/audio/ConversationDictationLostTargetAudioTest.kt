package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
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
    /** A reply deleted during recognition used to take the rest of a five-minute recording with it. */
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
        val access = recording.controller.composerAccess(ACCOUNT, GROUP)
        assertEquals(ConversationDictationComposerPhase.RemainingAudio, access.phase)
        assertTrue(recording.controller.canRetryComposerAudio(access))
        recording.controller.retryComposerAudio(access)
        recording.settle()
        assertEquals((0 until 300).toList(), recording.draftSeconds())
        assertEquals(ConversationDictationState.Idle, recording.state)
        assertEquals(0, recording.buffer.bufferedBytes)
    }

    /** A recording that was set aside is offered and retried in the same way once its reply is gone. */
    @Test
    fun setAsideRecordingOfAGoneReplyIsStillRetriedIntoTheDraft() {
        var replyAvailable = true
        val f =
            fixture(
                draft = TextFieldValue(""),
                platform = FakePlatform().apply { allowAudioParking = true },
                targetReplyAvailable = { replyAvailable },
            )
        f.platform.pendingCallerAudio = true
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()), REPLY_MESSAGE_ID)
        f.controller.paste()
        exhaustFinalNoMatch(f)
        assertTrue(f.controller.settleCurrentFailure())
        assertTrue(f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
        replyAvailable = false

        val access = f.controller.composerAccess(ACCOUNT, GROUP)
        assertTrue(f.controller.canRetryComposerAudio(access))
        f.controller.retryComposerAudio(access)
        f.scheduler.advanceBy(500L)
        f.platform.pendingCallerAudio = false
        f.platform.listener.onResult("kept words")

        assertEquals("kept words", f.drafts.getValue(key()).text)
        assertEquals(ConversationDictationState.Idle, f.controller.state)
    }
}
