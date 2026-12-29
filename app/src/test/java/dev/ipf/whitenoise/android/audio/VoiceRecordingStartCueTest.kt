package dev.ipf.whitenoise.android.audio

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/** A voice note is announced once, when its recorder has started and the take is still wanted. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceRecordingStartCueTest {
    /** Pressing record says nothing, the started recorder is announced once, right after its start. */
    @Test
    fun startedRecorderIsAnnouncedOnce() =
        runTest {
            withRecorder {
                assertTrue(controller.start())
                assertTrue("nothing is announced before the recorder opens", sessions.isEmpty())

                runCurrent()
                advanceTimeBy(1_000L)

                assertTrue(controller.isRecording)
                assertEquals(listOf("start", "announce"), sessions.single().events)
            }
        }

    /** A recorder that cannot open the microphone reports the failure and is never announced. */
    @Test
    fun failedStartIsNotAnnounced() =
        runTest {
            withRecorder {
                startFailure = IllegalStateException("microphone unavailable")
                assertTrue(controller.start())
                runCurrent()

                assertFalse(controller.isRecording)
                assertEquals(1, errors.size)
                assertEquals(listOf("start"), sessions.single().events.filter { it != "cancel" })
            }
        }

    /** Cancel while the recorder is opening the microphone closes it without an announcement. */
    @Test
    fun startCancelledWhileTheRecorderOpensIsNotAnnounced() =
        runTest {
            withRecorder {
                whileStarting = { controller.cancel() }
                assertTrue(controller.start())
                runCurrent()

                assertFalse(controller.isRecording)
                assertEquals(listOf("start", "cancel"), sessions.single().events)
            }
        }

    /** A release while the recorder is opening the microphone drops the take without an announcement. */
    @Test
    fun startReleasedWhileTheRecorderOpensIsNotAnnounced() =
        runTest {
            withRecorder {
                whileStarting = { controller.stop() }
                assertTrue(controller.start())
                runCurrent()

                assertFalse(controller.isRecording)
                assertEquals(listOf("start", "cancel"), sessions.single().events)
                assertTrue(completed.isEmpty())
            }
        }

    /** Pausing and continuing a take is the same take, so it is not announced again. */
    @Test
    fun resumedTakeIsNotAnnouncedAgain() =
        runTest {
            withRecorder {
                controller.start()
                runCurrent()
                controller.lock()
                controller.pauseCapture()
                runCurrent()
                assertTrue(controller.resume())
                runCurrent()

                assertEquals(1, sessions.single().events.count { it == "announce" })
            }
        }

    /** Every new take gets its own announcement, also one started while the previous take is still closing. */
    @Test
    fun eachTakeIsAnnouncedOnce() =
        runTest {
            withRecorder {
                controller.start()
                runCurrent()
                advanceTimeBy(2_000L)
                controller.stop()
                controller.start()
                runCurrent()
                advanceTimeBy(1_000L)
                runCurrent()

                assertEquals(2, sessions.size)
                assertEquals(listOf(1, 1), sessions.map { session -> session.events.count { it == "announce" } })
                assertEquals(1, completed.size)
            }
        }

    /** Runs [block] against a controller whose recorders only note what was asked of them. */
    private suspend fun TestScope.withRecorder(block: suspend Fixture.() -> Unit) {
        val fixture = Fixture(this)
        try {
            fixture.block()
        } finally {
            fixture.controller.release()
            runCurrent()
            AudioFocusOwner.release(AudioFocusOwner.Owner.Tts)
            fixture.output.deleteRecursively()
        }
    }

    private class Fixture(
        scope: TestScope,
    ) {
        val output: File = Files.createTempDirectory("voice-start-cue").toFile()
        val sessions = mutableListOf<Session>()
        val completed = mutableListOf<File>()
        val errors = mutableListOf<Throwable>()

        /** Makes every new recorder throw from start(), like a microphone that will not open. */
        var startFailure: Throwable? = null

        /** Runs inside the recorder's start(), where a person's cancel or release can land on a real phone. */
        var whileStarting: () -> Unit = {}
        private val main = StandardTestDispatcher(scope.testScheduler)
        val controller =
            VoiceRecordingController(
                context = ApplicationProvider.getApplicationContext<Context>(),
                outputDirectory = output,
                scope = scope,
                onPermissionRequest = { true },
                onRecordingComplete = { file, _ -> completed.add(file) },
                onError = errors::add,
                recorderFactory = { _, file, _ ->
                    Session(file, startFailure) { whileStarting() }.also(sessions::add)
                },
                mainDispatcher = main,
                recorderDispatcher = StandardTestDispatcher(scope.testScheduler, name = "voice-recorder-io"),
                elapsedRealtime = { scope.testScheduler.currentTime },
            )
    }

    /** A recorder that writes a fixed take and notes each call in order. */
    private class Session(
        private val file: File,
        private val startFailure: Throwable?,
        private val whileStarting: () -> Unit,
    ) : VoiceRecordingSession {
        val events = mutableListOf<String>()

        /** Opens the fake microphone, or throws [startFailure]. */
        override fun start() {
            events += "start"
            startFailure?.let { throw it }
            file.writeText("captured audio")
            whileStarting()
        }

        override fun announceStarted() {
            events += "announce"
        }

        override fun stop(): VoiceRecordingResult {
            events += "stop"
            return VoiceRecordingResult(file, 2_000L)
        }

        override fun cancel() {
            events += "cancel"
        }

        override fun pause() {
            events += "pause"
        }

        override fun resume() {
            events += "resume"
        }
    }
}
