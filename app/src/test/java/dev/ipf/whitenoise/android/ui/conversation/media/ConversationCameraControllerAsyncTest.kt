package dev.ipf.whitenoise.android.ui.conversation.media

import android.app.Application
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.Surface
import androidx.camera.core.ImageCapture
import androidx.camera.video.FileDescriptorOutputOptions
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** Behavioral tests for async I/O, stop-during-startup, and mode switches in [ConversationCameraController]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationCameraControllerAsyncTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    /** Stopping while openFileDescriptor is in flight clears session.recording without triggering an error toast. */
    @Test
    fun stopDuringAsyncStartupClearsRecordingWithoutError() {
        withCameraFixture { controller, session, ioQueue, drainAll ->
            val videoCapture = VideoCapture.withOutput(Recorder.Builder().build())
            session.mode = CameraMode.Video
            setPrivateField(controller, "videoCapture", videoCapture)

            val captured = mutableListOf<CameraCaptureKind>()
            var failures = 0
            controller.pressShutter(session, Surface.ROTATION_0, captured::add) { failures++ }
            assertTrue("pressShutter must enter recording state immediately", session.recording)
            assertEquals(1, ioQueue.size)

            controller.pressShutter(session, Surface.ROTATION_0, captured::add) { failures++ }
            drainAll()

            assertFalse("session.recording must clear cleanly when stop interrupts startup", session.recording)
            assertTrue("cancelled startup must not report a captured clip", captured.isEmpty())
            assertEquals("user-cancelled startup must not trigger an error toast", 0, failures)
            assertNull(getPrivateField(controller, "recordingOutput"))
        }
    }

    /** Mode switches while FD or output stream opening is in flight clear stale handles and fail cleanly. */
    @Test
    fun modeSwitchDuringInFlightOpenClearsStaleHandlesAndClosesOutputs() {
        withCameraFixture { controller, session, _, drainAll ->
            val owner = resumedOwner()
            val preview = PreviewView(context)
            val captured = mutableListOf<CameraCaptureKind>()
            var failures = 0

            // Video -> Photo while openFileDescriptor is queued.
            session.mode = CameraMode.Video
            setPrivateField(controller, "videoCapture", VideoCapture.withOutput(Recorder.Builder().build()))
            controller.pressShutter(session, Surface.ROTATION_0, captured::add) { failures++ }
            assertTrue(session.recording)
            controller.bind(owner, preview, CameraMode.Photo, front = false) {}
            assertNull(getPrivateField(controller, "videoCapture"))
            drainAll()
            assertFalse("mode switch during FD open must reset session.recording", session.recording)
            assertEquals(1, failures)
            assertNull(getPrivateField(controller, "recordingOutput"))

            // Photo -> Video while openOutputStream is queued.
            session.mode = CameraMode.Photo
            setPrivateField(controller, "imageCapture", ImageCapture.Builder().build())
            controller.pressShutter(session, Surface.ROTATION_0, captured::add) { failures++ }
            assertTrue(session.busy)
            controller.bind(owner, preview, CameraMode.Video, front = false) {}
            assertNull(getPrivateField(controller, "imageCapture"))
            drainAll()
            assertFalse("mode switch during stream open must reset session.busy", session.busy)
            assertEquals(2, failures)
        }
    }

    /** A throwing pending.start(...) closes the descriptor off Main and clears recordingOutput cleanly. */
    @Test
    fun startFailureClosesDescriptorAndResetsRecordingState() {
        withCameraFixture { controller, session, _, drainAll ->
            val videoCapture = VideoCapture.withOutput(Recorder.Builder().build())
            val busyFile = File(context.cacheDir, "camera-busy-${System.nanoTime()}.mp4")
            val busyFd =
                ParcelFileDescriptor.open(
                    busyFile,
                    ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE,
                )
            val busyRecording =
                videoCapture.output
                    .prepareRecording(context, FileDescriptorOutputOptions.Builder(busyFd).build())
                    .start(ContextCompat.getMainExecutor(context)) {}
            try {
                var failures = 0
                session.mode = CameraMode.Video
                setPrivateField(controller, "videoCapture", videoCapture)
                controller.pressShutter(session, Surface.ROTATION_0, {}) { failures++ }
                assertTrue(session.recording)
                drainAll()
                assertFalse("start failure must reset session.recording", session.recording)
                assertEquals(1, failures)
                assertNull(getPrivateField(controller, "recordingOutput"))
            } finally {
                busyRecording.stop()
                busyFd.close()
                busyFile.delete()
            }
        }
    }

    /** Runs [block] with a fresh [ConversationCameraController], queued IO executor, and temp output dir. */
    private fun withCameraFixture(
        block: (
            ConversationCameraController,
            ConversationCameraSession,
            ArrayDeque<Runnable>,
            () -> Unit,
        ) -> Unit,
    ) {
        val tempDir = File(context.cacheDir, "camera-controller-test-${System.nanoTime()}").apply { mkdirs() }
        val outputs =
            CameraOutputs(
                photo = Uri.fromFile(File(tempDir, "photo.jpg")),
                video = Uri.fromFile(File(tempDir, "video.mp4")),
            )
        val ioQueue = ArrayDeque<Runnable>()
        val controller = ConversationCameraController(context, outputs, ioExecutor = { ioQueue.addLast(it) })
        val session = ConversationCameraSession()

        fun drainAll() {
            while (ioQueue.isNotEmpty()) {
                ioQueue.removeFirst().run()
                shadowOf(Looper.getMainLooper()).idle()
            }
            shadowOf(Looper.getMainLooper()).idle()
        }

        try {
            block(controller, session, ioQueue, ::drainAll)
        } finally {
            controller.release()
            tempDir.deleteRecursively()
        }
    }

    private fun resumedOwner(): LifecycleOwner =
        object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
        }

    private fun getPrivateField(
        target: Any,
        name: String,
    ): Any? =
        target.javaClass.getDeclaredField(name).let {
            it.isAccessible = true
            it.get(target)
        }

    private fun setPrivateField(
        target: Any,
        name: String,
        value: Any?,
    ) {
        target.javaClass.getDeclaredField(name).let {
            it.isAccessible = true
            it.set(target, value)
        }
    }
}
