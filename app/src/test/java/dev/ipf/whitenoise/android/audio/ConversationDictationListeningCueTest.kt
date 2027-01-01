package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionSession as RecognitionSession

/** The start cue sounds once per dictation, when its microphone starts to listen, and ends with that capture. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationListeningCueTest : ConversationDictationControllerHarness() {
    /**
     * Starting says nothing, and the change to listening plays the cue once, with its deadline counted from the
     * moment the speech service was ready rather than from when the platform gets to it.
     */
    @Test
    fun cuePlaysOnceWhenListeningStarts() {
        val f = fixture(TextFieldValue())
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        assertTrue(f.controller.state is ConversationDictationState.Starting)
        assertEquals(0, f.platform.listeningCues)
        f.scheduler.advanceBy(400L)

        f.platform.listener.onReady()

        val listening = f.controller.state as ConversationDictationState.Listening
        assertEquals(1, f.platform.listeningCues)
        assertEquals(listening.startedAtElapsedMillis, f.platform.listeningCueAtElapsedMillis)
        assertEquals(f.scheduler.now(), f.platform.listeningCueAtElapsedMillis)
    }

    /** Setup precedes capture. Only the time since the recorder opened counts against the cue. */
    @Test
    fun slowSessionSetupStillCuesOnPromptReadiness() {
        lateinit var clock: FakeTimeoutScheduler
        val platform =
            object : FakePlatform() {
                override fun createSession(listener: ConversationDictationRecognitionListener): RecognitionSession {
                    val session = super.createSession(listener)
                    return object : RecognitionSession by session {
                        override var recorderStartedAtMillis: Long? = null
                            private set

                        override fun start() {
                            clock.sleepWithoutDispatch(200L)
                            session.start()
                            recorderStartedAtMillis = clock.now()
                            clock.sleepWithoutDispatch(20L)
                        }
                    }
                }
            }
        val f = recordingFixture(platform)
        clock = f.scheduler
        val expectedStart = clock.now() + 200L
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        clock.advanceBy(40L)
        platform.listener.onReady()

        assertEquals(1, platform.listeningCues)
        assertEquals(expectedStart, platform.listeningCueAtElapsedMillis)
    }

    /** The startup watchdog retries recognition while the same microphone has been live for thirty seconds. */
    @Test
    fun callerAudioStartTimeoutKeepsListeningWithoutALateCue() {
        val f = recordingFixture()
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.scheduler.advanceBy(CALLER_AUDIO_START_TIMEOUT_MILLIS)
        val listening = f.controller.state as ConversationDictationState.Listening
        assertEquals(listening.sessionId, f.controller.microphone.listeningSessionId)
        assertEquals(0, f.platform.listeningCues)

        f.scheduler.advanceBy(1_000L)
        assertEquals(2, f.platform.sessions.size)
        f.platform.listener.onReady()
        assertTrue(f.controller.state is ConversationDictationState.Listening)
        assertEquals(0, f.platform.listeningCues)
    }

    /** A late first ready callback must not silence speech the app is already capturing. */
    @Test
    fun callerAudioReadinessAfterTheCueWindowStaysSilent() {
        val f = recordingFixture()
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.scheduler.advanceBy(AndroidMicrophoneStartCue.START_BOUND_MILLIS + 1L)
        f.platform.listener.onReady()
        assertTrue(f.controller.state is ConversationDictationState.Listening)
        assertEquals(0, f.platform.listeningCues)
    }

    /** Local capture keeps listening through a busy service, even if its first ready callback never arrived. */
    @Test
    fun busyBeforeReadinessAnnouncesListeningOnceBeforeTheRetry() {
        val f = recordingFixture()
        val openedAt = f.scheduler.now()
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.scheduler.advanceBy(100L)
        f.platform.listener.onError(ConversationDictationFailure.RecognizerBusy)
        assertTrue(f.controller.state is ConversationDictationState.Listening)
        assertEquals(1, f.platform.listeningCues)
        assertEquals(openedAt, f.platform.listeningCueAtElapsedMillis)

        f.scheduler.advanceBy(1_000L)
        assertEquals(2, f.platform.sessions.size)
        f.platform.listener.onReady()
        assertEquals(1, f.platform.listeningCues)
        assertEquals(openedAt, f.platform.listeningCueAtElapsedMillis)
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

    /** A speech service that opens the microphone itself gets the cue too, once, like one that is handed audio. */
    @Test
    fun speechServiceThatOwnsTheMicrophoneGetsTheCueOnce() {
        val f = fixture(TextFieldValue())
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))

        f.platform.listener.onReady()
        val listening = f.controller.state as ConversationDictationState.Listening
        f.controller.playListeningCue(listening.sessionId)

        assertEquals(1, f.platform.listeningCues)
    }

    /** Cancel gives the microphone back, and a cue that still sounds is stopped with it, once. */
    @Test
    fun cancelStopsACueThatStillSounds() {
        val f = recordingFixture()
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.platform.listener.onReady()
        assertEquals(0, f.platform.listeningCueStops)

        f.controller.cancel()
        f.scheduler.advanceBy(1_000L)

        assertEquals(1, f.platform.listeningCueStops)
    }

    /** A dictation that fails right after it began to listen stops its cue as well. */
    @Test
    fun failureStopsACueThatStillSounds() {
        val f = fixture(TextFieldValue())
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.platform.listener.onReady()

        f.platform.listener.onError(ConversationDictationFailure.Unknown)
        f.scheduler.advanceBy(1_000L)

        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertEquals(1, f.platform.listeningCueStops)
    }

    /** A restart of the speech service keeps the microphone, so the cue is left to end by itself. */
    @Test
    fun speechServiceRestartDoesNotStopTheCue() {
        val f = recordingFixture()
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))
        f.platform.listener.onReady()

        f.platform.listener.onResult("segment")
        f.scheduler.advanceBy(1_000L)
        f.platform.listener.onReady()

        assertTrue(f.controller.state is ConversationDictationState.Listening)
        assertEquals(0, f.platform.listeningCueStops)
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
        val f = fixture(TextFieldValue())
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))

        f.platform.listener.onError(ConversationDictationFailure.Unknown)

        assertTrue(f.controller.state is ConversationDictationState.Failed)
        assertEquals(0, f.platform.listeningCues)
    }

    /** A service that never becomes ready times out without a sound. */
    @Test
    fun startThatTimesOutPlaysNoCue() {
        val f = fixture(TextFieldValue())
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
        assertEquals("no microphone opened, so no tap is felt", 0L, f.controller.microphone.listeningSessionId)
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
                /** Fails as a phone without an audio output would. */
                override fun playListeningCue(listeningAtElapsedMillis: Long): (() -> Unit)? = error("no audio output")
            }
        val f = recordingFixture(platform)
        f.controller.requestStart(ACCOUNT, GROUP, f.drafts.getValue(key()))

        f.platform.listener.onReady()

        assertTrue(f.controller.state is ConversationDictationState.Listening)
    }

    /** A recording that waits beside an earlier dictation is announced when its microphone opens. */
    @Test
    fun waitingRecordingPlaysItsCueWhenItsCaptureOpens() {
        val platform = FollowUpRecordingPlatform()
        val controller = controllerTranscribingADictation(platform, ACCOUNT, GROUP)

        assertTrue(controller.continueDictation())

        assertEquals(1, platform.listeningCues)
        val listening = controller.microphone.listeningSessionId
        assertEquals("the tap's vibration follows it", controller.gestureSessionId, listening)
    }

    /** A waiting recording whose microphone does not open is dropped without a sound. */
    @Test
    fun waitingRecordingThatCannotOpenPlaysNoCue() {
        val platform = FollowUpRecordingPlatform(captureOpens = false)
        val controller = controllerTranscribingADictation(platform, ACCOUNT, GROUP)

        controller.continueDictation()

        assertEquals(0, platform.listeningCues)
        assertEquals("nothing listens, so no tap is felt", 0L, controller.microphone.listeningSessionId)
    }

    /**
     * A waiting recording asked for while Android blocks the microphone opens no recorder: it would record silence.
     * It is dropped like any other that fails to start, with no sound and nothing listening for a tap to follow.
     */
    @Test
    fun waitingRecordingWithTheMicrophoneBlockedOpensNoRecorder() {
        val granted = ConversationDictationMicrophoneAccess.Granted
        for (blocked in ConversationDictationMicrophoneAccess.entries - granted) {
            val platform = FollowUpRecordingPlatform(access = { blocked })
            val controller = controllerTranscribingADictation(platform, ACCOUNT, GROUP)

            controller.continueDictation()

            assertEquals("$blocked opens no recorder", 0, platform.capturesBegun)
            assertEquals(0, platform.listeningCues)
            assertEquals(0L, controller.microphone.listeningSessionId)
            assertNull("the recording is dropped", controller.followUp.pending)
            assertFalse("the microphone is free again", controller.microphone.held)
        }
    }

    /** A waiting recording keeps its session when it is promoted, so listening again plays nothing more. */
    @Test
    fun promotedRecordingDoesNotPlayASecondCue() {
        val platform = FollowUpRecordingPlatform()
        val controller = controllerTranscribingADictation(platform, ACCOUNT, GROUP)
        assertTrue(controller.continueDictation())
        val promoted = requireNotNull(controller.followUp.pending)

        controller.playListeningCue(promoted.sessionId)

        assertEquals(1, platform.listeningCues)
    }

    /** A fixture whose speech service takes the audio White Noise records. */
    private fun recordingFixture(platform: FakePlatform = FakePlatform()): Fixture =
        fixture(TextFieldValue(), platform = platform.apply { sessionCallerAudioOwnedOverride = true })
}
