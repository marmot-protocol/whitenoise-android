package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionSession as RecognitionSession

/** The start cue sounds once per dictation, at the moment it starts to listen, and never for a start that died. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationListeningCueTest : ConversationDictationControllerHarness() {
    /** Starting says nothing, the change to listening plays the cue once and marks it as following the service. */
    @Test
    fun cuePlaysOnceWhenListeningStarts() {
        val f = fixture(TextFieldValue())
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        assertTrue(f.controller.state is ConversationDictationState.Starting)
        assertEquals(emptyList<Boolean>(), f.platform.listeningCues)

        f.platform.listener.onReady()

        assertTrue(f.controller.state is ConversationDictationState.Listening)
        assertEquals(listOf(true), f.platform.listeningCues)
    }

    /** Each recognized segment restarts the speech service, and its new ready signal plays no second cue. */
    @Test
    fun speechServiceRestartDoesNotPlayTheCueAgain() {
        val f = fixture(TextFieldValue())
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.platform.listener.onReady()

        repeat(3) {
            val generations = f.platform.sessions.size
            f.platform.listener.onResult("segment $it")
            f.scheduler.advanceBy(1_000L)
            assertEquals("the service restarted", generations + 1, f.platform.sessions.size)
            f.platform.listener.onReady()
            assertTrue(f.controller.state is ConversationDictationState.Listening)
        }

        assertEquals(listOf(true), f.platform.listeningCues)
    }

    /** A service that hears nothing is restarted too, and stays as quiet as a restart after speech. */
    @Test
    fun restartAfterNoSpeechDoesNotPlayTheCueAgain() {
        val f = fixture(TextFieldValue())
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.platform.listener.onReady()
        val generations = f.platform.sessions.size

        f.platform.listener.onError(ConversationDictationFailure.NoSpeech)
        f.scheduler.advanceBy(1_000L)
        assertEquals("the service restarted", generations + 1, f.platform.sessions.size)
        f.platform.listener.onReady()

        assertTrue(f.controller.state is ConversationDictationState.Listening)
        assertEquals(listOf(true), f.platform.listeningCues)
    }

    /** A speech service that cannot be created fails the start without a sound. */
    @Test
    fun startThatFailsBeforeTheServiceExistsPlaysNoCue() {
        val f = fixture(TextFieldValue(), platform = FakePlatform(createFailure = IllegalStateException("no service")))
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))

        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertEquals(emptyList<Boolean>(), f.platform.listeningCues)
    }

    /** A service that reports an error instead of readiness fails the start without a sound. */
    @Test
    fun startThatFailsBeforeReadinessPlaysNoCue() {
        val f = fixture(TextFieldValue())
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))

        f.platform.listener.onError(ConversationDictationFailure.Unknown)

        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertEquals(emptyList<Boolean>(), f.platform.listeningCues)
    }

    /** A service that never becomes ready times out without a sound. */
    @Test
    fun startThatTimesOutPlaysNoCue() {
        val f = fixture(TextFieldValue())
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))

        f.scheduler.advanceBy(ConversationDictationController.MAX_SESSION_MILLIS)

        assertTrue(f.controller.state !is ConversationDictationState.Listening)
        assertEquals(emptyList<Boolean>(), f.platform.listeningCues)
    }

    /** A microphone another recorder holds refuses the start without a sound. */
    @Test
    fun startRefusedByABusyMicrophonePlaysNoCue() {
        val f = fixture(TextFieldValue(), tryAcquireMicrophone = { false })
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))

        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertEquals(emptyList<Boolean>(), f.platform.listeningCues)
    }

    /** Cancel while starting stays silent, also when the cancelled service reports ready afterwards. */
    @Test
    fun startCancelledBeforeReadinessPlaysNoCue() {
        val f = fixture(TextFieldValue())
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        val cancelled = f.platform.listener

        f.controller.cancel()
        cancelled.onReady()

        assertTrue(f.controller.state is ConversationDictationState.Idle)
        assertEquals(emptyList<Boolean>(), f.platform.listeningCues)
    }

    /** Send while starting keeps the session in processing, so its late ready signal plays nothing. */
    @Test
    fun startFinishedBeforeReadinessPlaysNoCue() {
        val f = fixture(TextFieldValue())
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))

        f.controller.send()
        f.platform.listener.onReady()

        assertTrue(f.controller.state !is ConversationDictationState.Listening)
        assertEquals(emptyList<Boolean>(), f.platform.listeningCues)
    }

    /** A second dictation is a new session and gets its own cue. */
    @Test
    fun nextDictationPlaysItsOwnCue() {
        val f = fixture(TextFieldValue())
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.platform.listener.onReady()
        f.controller.cancel()
        f.scheduler.advanceBy(1_000L)

        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        if (f.controller.state is ConversationDictationState.Starting && f.platform.sessions.size == 1) {
            f.scheduler.advanceBy(1_000L)
        }
        f.platform.listener.onReady()

        assertTrue(f.controller.state is ConversationDictationState.Listening)
        assertEquals(listOf(true, true), f.platform.listeningCues)
    }

    /** A cue that cannot be played does not stop the dictation from listening. */
    @Test
    fun failingCueLeavesTheDictationListening() {
        val platform =
            object : FakePlatform() {
                override fun playListeningCue(afterProvider: Boolean): Boolean = error("no audio output")
            }
        val f = fixture(TextFieldValue(), platform = platform)
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))

        f.platform.listener.onReady()

        assertTrue(f.controller.state is ConversationDictationState.Listening)
    }

    /** A recording that waits beside an earlier dictation is announced when its microphone opens, without a service. */
    @Test
    fun waitingRecordingPlaysItsCueWhenItsCaptureOpens() {
        val platform = FollowUpPlatform()
        val controller = followUpController(platform)

        assertTrue(controller.continueDictation())

        assertEquals(listOf(false), platform.listeningCues)
    }

    /** A waiting recording whose microphone does not open is dropped without a sound. */
    @Test
    fun waitingRecordingThatCannotOpenPlaysNoCue() {
        val platform = FollowUpPlatform(captureOpens = false)
        val controller = followUpController(platform)

        controller.continueDictation()

        assertEquals(emptyList<Boolean>(), platform.listeningCues)
    }

    /** A waiting recording keeps its session when it is promoted, so listening again plays nothing more. */
    @Test
    fun promotedRecordingDoesNotPlayASecondCue() {
        val platform = FollowUpPlatform()
        val controller = followUpController(platform)
        assertTrue(controller.continueDictation())
        val promoted = requireNotNull(controller.followUp.pending)

        controller.enterListening(promoted.sessionId, promoted.target, readyAtElapsedMillis = 0L)

        assertEquals(listOf(false), platform.listeningCues)
    }

    /** Builds a controller whose first dictation is being transcribed, so Dictate records beside it. */
    private fun followUpController(platform: FollowUpPlatform): ConversationDictationController {
        val target =
            ConversationDictationTarget(ACCOUNT, GROUP, TextFieldValue(), 0L, ConversationDictationMode.InApp)
        return ConversationDictationController(
            platform = platform,
            readDraft = { _, _ -> ConversationDictationDraftSnapshot(TextFieldValue(), 0L) },
            writeDraft = { _, _, _, _ -> 0L },
            providerDisclosureAccepted = { true },
            markProviderDisclosureAccepted = {},
            scheduleTimeout = { _, _ -> ConversationDictationTimeoutHandle {} },
        ).apply {
            nextSessionId = 1L
            state = ConversationDictationState.Processing(1L, target)
            finishRequested = true
            foregroundMicrophoneRequired = false
        }
    }

    /** A platform that records for itself, so a second recording can wait beside the first. */
    private class FollowUpPlatform(
        private val captureOpens: Boolean = true,
    ) : ConversationDictationPlatform {
        val listeningCues = mutableListOf<Boolean>()

        override fun hasRecordAudioPermission() = true

        override fun recognitionAvailable() = true

        override fun followUpCaptureSupported() = true

        /** Records the cue request and reports it as heard. */
        override fun playListeningCue(afterProvider: Boolean): Boolean {
            listeningCues += afterProvider
            return true
        }

        override fun followUpCaptures() =
            object : ConversationDictationFollowUpCaptures {
                override fun beginFollowUp(sessionId: Long) = captureOpens

                override fun finishFollowUp(
                    sessionId: Long,
                    onClosed: () -> Unit,
                ): Boolean = true.also { onClosed() }

                override fun discardFollowUp(
                    sessionId: Long,
                    onClosed: () -> Unit,
                ): Boolean = true.also { onClosed() }

                override fun adoptFollowUp(sessionId: Long) = true
            }

        override fun createSession(listener: ConversationDictationRecognitionListener): RecognitionSession =
            object : RecognitionSession {
                override fun start() = Unit

                override fun stop() = Unit

                override fun cancel() = Unit

                override fun destroy() = Unit
            }
    }
}
