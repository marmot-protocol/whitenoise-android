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
 * Registered gate for a dictation whose recording could not be transcribed.
 *
 * Whatever ended it, the recording stays offered with Retry and Discard under foreground protection, and only
 * Discard, a finished retry or the end of its chat may destroy it. A new dictation never does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationKeptRecordingCoverageTest : ConversationDictationControllerHarness() {
    /** Speech the provider could not recognize keeps its recovery card after the recorder closed. */
    @Test
    fun unrecognizedSpeechStaysOfferedAfterTheMicrophoneCloses() {
        val f = failedShortDictation()

        assertKeptRecordingIsOffered(f)
        assertEquals("", f.drafts.getValue(key()).text)
    }

    /** An answered call ends the recording the same way, so its words are offered the same way. */
    @Test
    fun answeredCallStaysOfferedAfterTheMicrophoneCloses() {
        val f = parkingFixture()
        assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue("")))
        f.platform.listener.onReady()

        f.controller.interruptForAudioFocusLoss()

        assertKeptRecordingIsOffered(f)
        assertEquals(ConversationDictationFailure.Interrupted, failedState(f).reason)
    }

    /** Retry reads the kept recording again and puts its words into the draft without a new recording. */
    @Test
    fun retryPutsTheKeptWordsIntoTheDraft() {
        val f = failedShortDictation()
        val captures = f.platform.captureSessionsStarted

        f.controller.retryComposerAudio(f.controller.composerAccess(ACCOUNT, GROUP))
        f.scheduler.advanceBy(500L)
        f.platform.pendingCallerAudio = false
        f.platform.listener.onResult("fifty two")

        assertEquals("fifty two", f.drafts.getValue(key()).text)
        assertEquals(captures, f.platform.captureSessionsStarted)
        assertTrue(f.controller.state is ConversationDictationState.Idle)
        assertFalse(f.controller.hasDurableSession)
    }

    /** Dictating again in the same chat records at once and leaves the earlier recording to be retried. */
    @Test
    fun newDictationInTheSameChatNeverDestroysTheKeptRecording() {
        val f = failedShortDictation()

        f.controller.requestFreshComposerStart(ACCOUNT, GROUP, TextFieldValue(""), null)
        f.scheduler.advanceBy(500L)

        assertEquals(0, f.platform.parkedAudioDiscards)
        assertTrue(f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
        assertTrue(f.controller.captureInProgress)
        f.platform.listener.onReady()
        f.controller.paste()
        f.platform.listener.onResult("second")
        assertEquals("second", f.drafts.getValue(key()).text)
        val kept = f.controller.composerAccess(ACCOUNT, GROUP)
        assertEquals(ConversationDictationComposerPhase.RemainingAudio, kept.phase)
        assertTrue(f.controller.canRetryComposerAudio(kept))
    }

    /** Dictating in another chat records at once and leaves the first chat's recording in the first chat. */
    @Test
    fun newDictationInAnotherChatNeverDestroysTheKeptRecording() {
        val f = failedShortDictation()
        val other = ACCOUNT to "other-chat"
        f.drafts[other] = TextFieldValue("")

        f.controller.requestFreshComposerStart(ACCOUNT, other.second, TextFieldValue(""), null)
        f.scheduler.advanceBy(500L)

        assertEquals(0, f.platform.parkedAudioDiscards)
        assertTrue(f.controller.hasParkedComposerAudio(ACCOUNT, GROUP))
        assertTrue(f.controller.captureInProgress)
        assertEquals(
            other.second,
            f.controller.state.target
                ?.groupIdHex,
        )
    }

    /** Every offered recording keeps its audio, its actions and the service that protects them. */
    private fun assertKeptRecordingIsOffered(f: Fixture) {
        val access = f.controller.composerAccess(ACCOUNT, GROUP)
        assertEquals(ConversationDictationComposerPhase.RemainingAudio, access.phase)
        assertTrue(f.controller.canRetryComposerAudio(access))
        assertTrue("the Dictation needs attention card needs its service", f.controller.hasDurableSession)
        assertTrue(f.controller.recoveryHandedToComposer)
        assertFalse(f.controller.foregroundMicrophoneRequired)
        assertFalse(f.controller.completionControlsRequired)
        assertEquals(0, f.platform.parkedAudioDiscards)
    }

    /** The published failure that carries a kept recording. */
    private fun failedState(f: Fixture) = f.controller.state as ConversationDictationState.Failed

    /** A short dictation whose only chunk came back without a match until the retry budget ended. */
    private fun failedShortDictation(): Fixture =
        parkingFixture().also { f ->
            assertTrue(f.controller.requestStart(ACCOUNT, GROUP, TextFieldValue("")))
            f.platform.listener.onReady()
            f.controller.paste()
            exhaustFinalNoMatch(f)
        }

    /** Caller-owned audio that can be set aside, as the production platform does. */
    private fun parkingFixture(): Fixture =
        fixture(draft = TextFieldValue("")).also { f ->
            f.platform.allowAudioParking = true
            f.platform.pendingCallerAudio = true
        }
}
