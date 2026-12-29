package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionSession as RecognitionSession

/** The start cue sounds once per dictation, when White Noise's own microphone starts to listen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationListeningCueTest : ConversationDictationControllerHarness() {
    /** Starting says nothing, and the change to listening plays the cue once. */
    @Test
    fun cuePlaysOnceWhenListeningStarts() {
        val f = recordingFixture()
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        assertTrue(f.controller.state is ConversationDictationState.Starting)
        assertEquals(0, f.platform.listeningCues)

        f.platform.listener.onReady()

        assertTrue(f.controller.state is ConversationDictationState.Listening)
        assertEquals(1, f.platform.listeningCues)
    }

    /** Each recognized segment restarts the speech service, and its new ready signal plays no second cue. */
    @Test
    fun speechServiceRestartDoesNotPlayTheCueAgain() {
        val f = recordingFixture()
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

        assertEquals(1, f.platform.listeningCues)
    }

    /** A service that hears nothing is restarted too, and stays as quiet as a restart after speech. */
    @Test
    fun restartAfterNoSpeechDoesNotPlayTheCueAgain() {
        val f = recordingFixture()
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.platform.listener.onReady()
        val generations = f.platform.sessions.size

        f.platform.listener.onError(ConversationDictationFailure.NoSpeech)
        f.scheduler.advanceBy(1_000L)
        assertEquals("the service restarted", generations + 1, f.platform.sessions.size)
        f.platform.listener.onReady()

        assertTrue(f.controller.state is ConversationDictationState.Listening)
        assertEquals(1, f.platform.listeningCues)
    }

    /**
     * A speech service that opens the microphone itself gets no cue from the app, which could not keep the sound
     * out of that service's audio. The dictation listens all the same.
     */
    @Test
    fun speechServiceThatOwnsTheMicrophoneGetsNoCue() {
        val f = fixture(TextFieldValue())
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))

        f.platform.listener.onReady()

        assertTrue(f.controller.state is ConversationDictationState.Listening)
        assertEquals(0, f.platform.listeningCues)
    }

    /** The session's one cue is decided at its first ready signal, so nothing later in the session can add one. */
    @Test
    fun sessionWithoutACueStaysWithoutOne() {
        val f = fixture(TextFieldValue())
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.platform.listener.onReady()
        val listening = f.controller.state as ConversationDictationState.Listening

        f.controller.playListeningCue(listening.sessionId, appOwnsCapture = true)

        assertEquals(0, f.platform.listeningCues)
    }

    /** A speech service that cannot be created fails the start without a sound. */
    @Test
    fun startThatFailsBeforeTheServiceExistsPlaysNoCue() {
        val f = recordingFixture(FakePlatform(createFailure = IllegalStateException("no service")))
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))

        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertEquals(0, f.platform.listeningCues)
    }

    /** A service that reports an error instead of readiness fails the start without a sound. */
    @Test
    fun startThatFailsBeforeReadinessPlaysNoCue() {
        val f = recordingFixture()
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))

        f.platform.listener.onError(ConversationDictationFailure.Unknown)

        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertEquals(0, f.platform.listeningCues)
    }

    /** A service that never becomes ready times out without a sound. */
    @Test
    fun startThatTimesOutPlaysNoCue() {
        val f = recordingFixture()
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))

        f.scheduler.advanceBy(ConversationDictationController.MAX_SESSION_MILLIS)

        assertTrue(f.controller.state !is ConversationDictationState.Listening)
        assertEquals(0, f.platform.listeningCues)
    }

    /** A microphone another recorder holds refuses the start without a sound. */
    @Test
    fun startRefusedByABusyMicrophonePlaysNoCue() {
        val platform = FakePlatform().apply { sessionCallerAudioOwnedOverride = true }
        val f = fixture(TextFieldValue(), platform = platform, tryAcquireMicrophone = { false })
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))

        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertEquals(0, f.platform.listeningCues)
    }

    /** Cancel while starting stays silent, also when the cancelled service reports ready afterwards. */
    @Test
    fun startCancelledBeforeReadinessPlaysNoCue() {
        val f = recordingFixture()
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        val cancelled = f.platform.listener

        f.controller.cancel()
        cancelled.onReady()

        assertTrue(f.controller.state is ConversationDictationState.Idle)
        assertEquals(0, f.platform.listeningCues)
    }

    /** Send while starting keeps the session in processing, so its late ready signal plays nothing. */
    @Test
    fun startFinishedBeforeReadinessPlaysNoCue() {
        val f = recordingFixture()
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))

        f.controller.send()
        f.platform.listener.onReady()

        assertTrue(f.controller.state !is ConversationDictationState.Listening)
        assertEquals(0, f.platform.listeningCues)
    }

    /** A request that only finishes audio already recorded opens no microphone, so its ready signal is silent. */
    @Test
    fun requestThatOnlyFinishesRecordedAudioPlaysNoCue() {
        val f = recordingFixture()
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        val starting = f.controller.state as ConversationDictationState.Starting
        f.controller.finishRequested = true

        f.platform.listener.onReady()

        assertTrue(f.controller.state is ConversationDictationState.Listening)
        assertEquals(0, f.platform.listeningCues)
        f.controller.finishRequested = false
        f.controller.enterListening(starting.sessionId, starting.target, readyAtElapsedMillis = 0L)
        assertEquals("the session's cue stays decided", 0, f.platform.listeningCues)
    }

    /** A second dictation is a new session and gets its own cue. */
    @Test
    fun nextDictationPlaysItsOwnCue() {
        val f = recordingFixture()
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
        assertEquals(2, f.platform.listeningCues)
    }

    /** A cue that cannot be played does not stop the dictation from listening. */
    @Test
    fun failingCueLeavesTheDictationListening() {
        val platform =
            object : FakePlatform() {
                override fun playListeningCue(): Boolean = error("no audio output")
            }
        val f = recordingFixture(platform)
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))

        f.platform.listener.onReady()

        assertTrue(f.controller.state is ConversationDictationState.Listening)
    }

    /** A recording that waits beside an earlier dictation is announced when its microphone opens. */
    @Test
    fun waitingRecordingPlaysItsCueWhenItsCaptureOpens() {
        val platform = FollowUpPlatform()
        val controller = followUpController(platform)

        assertTrue(controller.continueDictation())

        assertEquals(1, platform.listeningCues)
    }

    /** A waiting recording whose microphone does not open is dropped without a sound. */
    @Test
    fun waitingRecordingThatCannotOpenPlaysNoCue() {
        val platform = FollowUpPlatform(captureOpens = false)
        val controller = followUpController(platform)

        controller.continueDictation()

        assertEquals(0, platform.listeningCues)
    }

    /** A waiting recording keeps its session when it is promoted, so listening again plays nothing more. */
    @Test
    fun promotedRecordingDoesNotPlayASecondCue() {
        val platform = FollowUpPlatform()
        val controller = followUpController(platform)
        assertTrue(controller.continueDictation())
        val promoted = requireNotNull(controller.followUp.pending)

        controller.playListeningCue(promoted.sessionId, appOwnsCapture = true)

        assertEquals(1, platform.listeningCues)
    }

    /** A fixture whose speech service takes the audio White Noise records, the route that gets a cue. */
    private fun recordingFixture(platform: FakePlatform = FakePlatform()): Fixture =
        fixture(TextFieldValue(), platform = platform.apply { sessionCallerAudioOwnedOverride = true })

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
        var listeningCues = 0

        override fun hasRecordAudioPermission() = true

        override fun recognitionAvailable() = true

        override fun followUpCaptureSupported() = true

        /** Counts the cue request and reports it as heard. */
        override fun playListeningCue(): Boolean {
            listeningCues += 1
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
