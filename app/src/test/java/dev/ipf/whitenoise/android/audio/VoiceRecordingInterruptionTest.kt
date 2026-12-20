package dev.ipf.whitenoise.android.audio

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceRecordingInterruptionTest {
    /** Keeps a lock gesture accepted while recorder preparation is still suspended. */
    @Test
    fun lockAcceptedDuringPreparationSurvivesNativeStart() =
        runTest {
            withRecording {
                assertTrue(controller.start())
                controller.lock()
                runCurrent()
                assertTrue(controller.isRecording)
                assertTrue(controller.locked)
            }
        }

    /** A native start that fails after a tap-lock clears the lock, so no Stop or Delete is left without a take. */
    @Test
    fun failedNativeStartAfterALockClearsTheLock() =
        runTest {
            val errors = mutableListOf<Throwable>()
            withRecording(onError = errors::add) {
                nativeStartFailure = IllegalStateException("microphone unavailable")
                assertTrue(controller.start())
                controller.lock()
                runCurrent()
                assertFalse(controller.isRecording)
                assertFalse("a failed start must not leave the locked controls up", controller.locked)
                assertEquals(1, errors.size)
            }
        }

    /** Repeated stop signals deliver one interrupted take without advancing the ordinary tail delay. */
    @Test
    fun interruptPreservesExactlyOneTakeWithoutTheNormalTail() =
        runTest {
            withRecording {
                controller.start()
                runCurrent()
                advanceTimeBy(2_000L)
                controller.interrupt()
                controller.stop()
                controller.interrupt()
                runCurrent()
                assertFalse(controller.isRecording)
                assertEquals(1, sessions.single().stops)
                assertEquals(1, completed.size)
                assertEquals(listOf(VoiceRecordingStopReason.Interrupted), reasons)
                assertFalse(coordinator.isOwnedBy(controller))
            }
        }

    /** A silenced session finalizes its take without interrupting a later replacement session. */
    @Test
    fun silencedCaptureStopsTheTimerAndRetiredSessionCannotStopANewTake() =
        runTest {
            withRecording {
                controller.start()
                runCurrent()
                val first = sessions.single()
                first.captureInterrupted = true
                advanceTimeBy(50L)
                runCurrent()
                assertFalse(controller.isRecording)
                assertEquals(1, completed.size)
                controller.start()
                runCurrent()
                advanceTimeBy(100L)
                runCurrent()
                assertTrue(controller.isRecording)
                assertEquals(0, sessions.last().stops)
                assertEquals(1, completed.size)
            }
        }

    /** An interrupted pending start publishes no take and relinquishes its microphone lease. */
    @Test
    fun interruptionBeforePreparationDoesNotPublishOrLeakARecorder() =
        runTest {
            withRecording {
                controller.start()
                controller.lock()
                controller.interrupt()
                runCurrent()
                assertFalse(controller.isRecording)
                assertTrue(completed.isEmpty())
                assertTrue(reasons.isEmpty())
                assertFalse(coordinator.isOwnedBy(controller))
            }
        }

    /** Crossing the cap delivers one limit result and gives the next take a fresh warning budget. */
    @Test
    fun capWarnsThenFinalizesOnceAndTheNextTakeResetsItsBudget() =
        runTest {
            withRecording {
                controller.start()
                runCurrent()
                advanceTimeBy(269_950L)
                runCurrent()
                assertFalse(controller.isNearLimit)
                advanceTimeBy(50L)
                runCurrent()
                assertTrue(controller.isNearLimit)
                assertEquals(30_000L, controller.remainingMs)
                advanceTimeBy(30_000L)
                runCurrent()
                assertFalse(controller.isRecording)
                assertEquals(1, completed.size)
                assertEquals(listOf(VoiceRecordingStopReason.LimitReached), reasons)
                controller.stop()
                assertEquals(1, sessions.single().stops)
                controller.start()
                runCurrent()
                assertFalse(controller.isNearLimit)
                assertEquals(VoiceRecordingController.MAX_RECORDING_MS, controller.remainingMs)
            }
        }

    /** Ordinary release waits for trailing audio, while cancellation adds no review result. */
    @Test
    fun ordinaryReleaseRetainsItsTailAndCancellationNeverOffersAReview() =
        runTest {
            withRecording {
                controller.start()
                runCurrent()
                controller.stop()
                runCurrent()
                assertTrue(completed.isEmpty())
                // Still capturing the tail: the screen reader must not speak into it yet.
                assertTrue(controller.isFinalizing)
                advanceTimeBy(VoiceRecordingController.RECORDING_TAIL_MS)
                runCurrent()
                assertEquals(1, completed.size)
                assertFalse(controller.isFinalizing)
                assertTrue(reasons.isEmpty())
                controller.start()
                runCurrent()
                controller.cancel()
                // The discarded take keeps the microphone until its recorder is released.
                assertTrue(controller.isFinalizing)
                runCurrent()
                assertFalse(controller.isFinalizing)
                assertEquals(1, completed.size)
                assertFalse(coordinator.isOwnedBy(controller))
            }
        }

    /** Focus loss finalizes capture, but ducking and stale listeners cannot stop the active replacement. */
    @Test
    fun audioFocusLossFinalizesAndRetiredFocusCannotInterruptReplacement() =
        runTest {
            withRecording {
                val context = ApplicationProvider.getApplicationContext<Context>()
                val audio = shadowOf(context.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
                controller.start()
                runCurrent()
                val oldFocus = audio.lastAudioFocusRequest.listener
                oldFocus.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
                runCurrent()
                assertTrue(controller.isRecording)
                assertTrue(completed.isEmpty())
                oldFocus.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
                runCurrent()
                assertFalse(controller.isRecording)
                assertEquals(1, completed.size)
                assertEquals(listOf(VoiceRecordingStopReason.Interrupted), reasons)
                controller.start()
                runCurrent()
                oldFocus.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
                runCurrent()
                assertTrue(controller.isRecording)
                assertEquals(1, completed.size)
            }
        }

    /** Another in-app sound pauses the take in place; only the user's resume continues it. */
    @Test
    fun inAppHandoffPausesTheTakeAndUserResumeContinuesIt() =
        runTest {
            withRecording {
                controller.start()
                runCurrent()
                controller.lock()
                advanceTimeBy(1_000L)
                runCurrent()
                val capturedBeforePause = controller.elapsedMs
                var ttsSurrenders = 0
                assertTrue(
                    AudioFocusOwner.acquire(
                        owner = AudioFocusOwner.Owner.Tts,
                        audioAttributes = AudioFocusOwner.ttsSpeechAttributes,
                        focusGain = AudioManager.AUDIOFOCUS_GAIN,
                        onFocusLoss = {},
                        onOwnerSurrender = { ttsSurrenders++ },
                    ),
                )
                runCurrent()
                val session = sessions.single()
                assertTrue(controller.isRecording)
                assertTrue(controller.isPaused)
                assertTrue(controller.locked)
                assertEquals(1, session.pauses)

                advanceTimeBy(5_000L)
                runCurrent()
                assertEquals(capturedBeforePause, controller.elapsedMs)
                assertEquals(0, session.resumes)
                assertTrue(completed.isEmpty())

                assertTrue(controller.resume())
                runCurrent()
                assertEquals(1, ttsSurrenders)
                assertFalse(controller.isPaused)
                assertEquals(1, session.resumes)
                advanceTimeBy(500L)
                runCurrent()
                assertEquals(capturedBeforePause + 500L, controller.elapsedMs)

                controller.stop()
                advanceTimeBy(VoiceRecordingController.RECORDING_TAIL_MS)
                runCurrent()
                assertEquals(1, session.stops)
                assertEquals(1, completed.size)
                assertFalse(controller.isPaused)
            }
        }

    /** Rapid pause-resume-pause before the recorder thread drains applies only net state transitions. */
    @Test
    fun rapidPauseResumePauseSkipsRedundantNativeTransitions() =
        runTest {
            val recorderThread = HeldDispatcher()
            withRecording(recorderDispatcher = recorderThread) {
                controller.start()
                runCurrent()
                recorderThread.runQueued()
                runCurrent()
                val session = sessions.single()

                controller.pauseCapture()
                assertTrue(controller.resume())
                runCurrent()
                recorderThread.runQueued()
                runCurrent()
                assertEquals("cancelled pause before dispatch must not pause natively", 0, session.pauses)
                assertEquals("redundant resume must not call native resume", 0, session.resumes)

                controller.pauseCapture()
                assertTrue(controller.resume())
                controller.pauseCapture()
                runCurrent()
                recorderThread.runQueued()
                runCurrent()
                assertEquals("pause-resume-pause must call native pause once", 1, session.pauses)
                assertEquals("pause-resume-pause must not call native resume", 0, session.resumes)
            }
        }

    /** Cancelling finalization while pause() is blocked on recorderDispatcher waits for pause() before cancel(). */
    @Test
    fun cancellingFinalizeWaitsForInFlightPauseBeforeCallingCancel() =
        runTest {
            val recorderThread = HeldDispatcher()
            withRecording(recorderDispatcher = recorderThread) {
                controller.start()
                runCurrent()
                recorderThread.runQueued()
                runCurrent()
                val session = sessions.single()

                // Queue pause() on recorderThread without running it yet, then stop() + cancel() during tail wait.
                controller.pauseCapture()
                runCurrent()
                controller.stop()
                runCurrent()
                controller.cancel()
                runCurrent()

                assertEquals("cancel() must not run while pause() is still pending", 0, session.cancels)
                // Run the cleanup first, as a second IO thread could; it must wait for the queued pause().
                recorderThread.runLast()
                assertEquals("cancel() must wait until pause() finishes its coroutine", 0, session.cancels)
                recorderThread.runNext()
                assertEquals(1, session.pauses)
                runCurrent()
                recorderThread.runQueued()
                runCurrent()

                assertEquals(listOf("pause", "cancel"), session.events)
                assertEquals(1, session.cancels)
                assertFalse(controller.isFinalizing)
                assertFalse(coordinator.isOwnedBy(controller))
            }
        }

    /** Stop after Pause skips the tail even while an earlier Resume is still finishing on the recorder thread. */
    @Test
    fun stopAfterPendingPauseSkipsTheTailBehindAnInFlightResume() =
        runTest {
            val recorderThread = HeldDispatcher()
            withRecording(recorderDispatcher = recorderThread) {
                controller.start()
                runCurrent()
                recorderThread.runQueued()
                runCurrent()
                controller.lock()
                val session = sessions.single()
                controller.pauseCapture()
                runCurrent()
                recorderThread.runQueued()
                runCurrent()
                assertEquals(1, session.pauses)

                // Resume stays queued on the recorder thread through Pause and Stop.
                assertTrue(controller.resume())
                runCurrent()
                controller.pauseCapture()
                controller.stop()
                runCurrent()
                val stoppedAt = testScheduler.currentTime
                while (recorderThread.hasQueued) {
                    recorderThread.runQueued()
                    runCurrent()
                }

                assertEquals(
                    "Stop must follow the in-flight resume without a tail",
                    listOf("pause", "resume", "stop", "cancel"),
                    session.events,
                )
                assertEquals(stoppedAt, testScheduler.currentTime)
                assertEquals(1, completed.size)
            }
        }

    /** A take paused by another in-app sound can still be sent for review or discarded. */
    @Test
    fun pausedTakeCanBeInterruptedIntoReview() =
        runTest {
            withRecording {
                controller.start()
                runCurrent()
                AudioFocusOwner.acquire(
                    owner = AudioFocusOwner.Owner.Tts,
                    audioAttributes = AudioFocusOwner.ttsSpeechAttributes,
                    focusGain = AudioManager.AUDIOFOCUS_GAIN,
                    onFocusLoss = {},
                    onOwnerSurrender = {},
                )
                runCurrent()
                assertTrue(controller.isPaused)
                controller.interrupt()
                runCurrent()
                assertFalse(controller.isRecording)
                assertFalse(controller.isPaused)
                assertEquals(1, completed.size)
                assertFalse(coordinator.isOwnedBy(controller))
                AudioFocusOwner.release(AudioFocusOwner.Owner.Tts)
            }
        }

    /** Disposal during encoder stop removes finalized bytes that never reached the review owner. */
    @Test
    fun disposalDuringInterruptedEncoderStopDeletesTheUnclaimedFile() =
        runTest {
            withRecording {
                controller.start()
                runCurrent()
                val captured = output.listFiles()!!.single()
                sessions.single().onStop = { controller.release() }
                controller.interrupt()
                runCurrent()
                assertEquals(1, sessions.single().stops)
                assertTrue(completed.isEmpty())
                assertFalse(captured.exists())
                assertFalse(coordinator.isOwnedBy(controller))
            }
        }

    /** A failed interrupted save reports its dedicated error without claiming a reviewable take. */
    @Test
    fun failedInterruptedFinalizationReportsSaveFailureWithoutInventingAReview() =
        runTest {
            val errors = mutableListOf<Throwable>()
            withRecording(onError = errors::add) {
                controller.start()
                runCurrent()
                sessions.single().saveable = false
                controller.interrupt()
                runCurrent()
                assertTrue(completed.isEmpty())
                assertTrue(reasons.isEmpty())
                assertTrue(errors.single() is VoiceRecordingSaveException)
                assertFalse(coordinator.isOwnedBy(controller))
            }
        }

    /** Only a stopped take shows Closing until review receives it; a cancelled take never claims to be saved. */
    @Test
    fun closingIsVisibleOnlyForATakeHeadedToReview() =
        runTest {
            withRecording {
                controller.start()
                runCurrent()
                controller.stop()
                assertFalse(controller.isRecording)
                assertTrue(controller.isClosing)
                advanceTimeBy(VoiceRecordingController.RECORDING_TAIL_MS)
                runCurrent()
                assertEquals(1, completed.size)
                assertFalse(controller.isClosing)

                controller.start()
                runCurrent()
                controller.cancel()
                assertFalse(controller.isClosing)
                runCurrent()
                assertFalse(controller.isClosing)
                assertEquals(1, completed.size)
            }
        }

    /**
     * A discarded take's native close finishes before a replacement take opens a recorder, and the close then
     * leaves the microphone lease to the newer take (#3707).
     */
    @Test
    fun discardedTakeCloseFinishesBeforeAReplacementTakeOpensARecorder() =
        runTest {
            val recorderThread = HeldDispatcher()
            withRecording(recorderDispatcher = recorderThread) {
                controller.start()
                runCurrent()
                recorderThread.runQueued()
                runCurrent()
                val discarded = sessions.single()
                assertTrue(controller.isRecording)

                controller.cancel()
                assertTrue(controller.start())
                runCurrent()
                assertEquals("no recorder opens while the discarded one is closing", 1, sessions.size)
                assertEquals(0, discarded.cancels)

                recorderThread.runQueued()
                assertEquals(1, discarded.cancels)
                // The close's bookkeeping runs on main, then the discard job finishes on the recorder thread.
                runCurrent()
                recorderThread.runQueued()
                runCurrent()
                assertEquals(2, sessions.size)
                // The replacement's native start.
                recorderThread.runQueued()
                runCurrent()
                assertTrue(controller.isRecording)
                assertTrue("the replacement take keeps the lease", coordinator.isOwnedBy(controller))
            }
        }

    /** Pressing the microphone again while a take closes records a new take and still delivers the old one. */
    @Test
    fun restartDuringClosingRecordsAgainAndClosingClears() =
        runTest {
            withRecording {
                controller.start()
                runCurrent()
                controller.stop()
                assertTrue(controller.isClosing)
                assertTrue(controller.start())
                assertTrue(controller.isRecording)
                runCurrent()
                assertEquals(1, completed.size)
                assertFalse(controller.isClosing)
                assertTrue(controller.isRecording)
                assertEquals(2, sessions.size)
            }
        }

    /**
     * Focus loss that aborts a restart after the old take finished closing (which skipped its lease release
     * because the restart owned it) still frees the microphone instead of leaking the lease.
     */
    @Test
    fun abortedRestartAfterTheOldTakeClosesReleasesTheMicrophoneLease() =
        runTest {
            val recorderThread = HeldDispatcher()
            withRecording(recorderDispatcher = recorderThread) {
                val context = ApplicationProvider.getApplicationContext<Context>()
                val audio = shadowOf(context.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
                controller.start()
                runCurrent()
                recorderThread.runQueued()
                runCurrent()
                val focus = audio.lastAudioFocusRequest.listener
                controller.stop()
                assertTrue("a restart while the old take closes", controller.start())
                runCurrent()
                // The old take's native stop, its delivery on main, then its native close.
                recorderThread.runQueued()
                runCurrent()
                recorderThread.runQueued()
                // Focus is lost before the old take's main-thread cleanup and the restart's resumption run.
                focus.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
                runCurrent()

                assertFalse(controller.isRecording)
                assertFalse(controller.isFinalizing)
                assertEquals("the aborted restart opens no recorder", 1, sessions.size)
                assertEquals(1, completed.size)
                assertFalse("the aborted restart must release the lease", coordinator.isOwnedBy(controller))
            }
        }

    /** Releases the fixture controller and temporary files even when a recording assertion fails. */
    private fun TestScope.withRecording(
        onError: (Throwable) -> Unit = { throw it },
        recorderDispatcher: CoroutineDispatcher? = null,
        block: Fixture.() -> Unit,
    ) {
        val fixture = Fixture(this, onError, recorderDispatcher)
        try {
            fixture.block()
        } finally {
            fixture.controller.release()
            runCurrent()
            // Work parked on a held recorder thread must finish, or runTest waits on it forever.
            (recorderDispatcher as? HeldDispatcher)?.let { held ->
                while (held.hasQueued) {
                    held.runQueued()
                    runCurrent()
                }
            }
            AudioFocusOwner.release(AudioFocusOwner.Owner.Tts)
            fixture.output.deleteRecursively()
        }
    }

    private class Fixture(
        scope: TestScope,
        onError: (Throwable) -> Unit,
        recorderDispatcher: CoroutineDispatcher?,
    ) {
        val output: File = Files.createTempDirectory("voice-interruption").toFile()
        val coordinator = MicrophoneCaptureCoordinator()
        val sessions = mutableListOf<Session>()
        val completed = mutableListOf<File>()
        val reasons = mutableListOf<VoiceRecordingStopReason>()

        /** Makes every new native session throw from start(), like a microphone that will not open. */
        var nativeStartFailure: Throwable? = null
        private val dispatcher = StandardTestDispatcher(scope.testScheduler)
        val controller =
            VoiceRecordingController(
                context = ApplicationProvider.getApplicationContext<Context>(),
                outputDirectory = output,
                scope = scope,
                onPermissionRequest = { true },
                onRecordingComplete = { file, _ -> completed.add(file) },
                onError = onError,
                microphoneCaptures = coordinator,
                recorderFactory = { _, file, _ -> Session(file, nativeStartFailure).also(sessions::add) },
                mainDispatcher = dispatcher,
                recorderDispatcher =
                    recorderDispatcher ?: StandardTestDispatcher(scope.testScheduler, name = "voice-recorder-io"),
                elapsedRealtime = { scope.testScheduler.currentTime },
                onAutomaticStop = reasons::add,
            )
    }

    /** Stands in for the recorder thread: queued work runs only when the test releases it. */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val queued = ArrayDeque<Runnable>()

        val hasQueued: Boolean
            get() = queued.isNotEmpty()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            queued.addLast(block)
        }

        fun runQueued() {
            while (queued.isNotEmpty()) queued.removeFirst().run()
        }

        fun runNext() {
            if (queued.isNotEmpty()) queued.removeFirst().run()
        }

        fun runLast() {
            if (queued.isNotEmpty()) queued.removeLast().run()
        }
    }

    private class Session(
        private val file: File,
        private val startFailure: Throwable? = null,
    ) : VoiceRecordingSession {
        override var captureInterrupted = false
        var stops = 0
        var saveable = true
        var onStop: (() -> Unit)? = null
        var pauses = 0
        var resumes = 0
        var cancels = 0
        val events = mutableListOf<String>()

        /** Creates deterministic captured bytes without invoking the platform encoder, or throws [startFailure]. */
        override fun start() {
            startFailure?.let { throw it }
            file.writeText("captured audio")
        }

        /** Counts finalization and optionally simulates an unsaveable capture or disposal race. */
        override fun stop(): VoiceRecordingResult? {
            stops++
            events.add("stop")
            onStop?.invoke()
            if (!saveable) {
                file.delete()
                return null
            }
            return VoiceRecordingResult(file, 2_000L)
        }

        override fun pause() {
            pauses++
            events.add("pause")
        }

        override fun resume() {
            resumes++
            events.add("resume")
        }

        /** Deletes an unfinished fake capture while leaving an already finalized result to its owner. */
        override fun cancel() {
            cancels++
            events.add("cancel")
            if (stops == 0) file.delete()
        }
    }
}
