package dev.ipf.whitenoise.android.ui.conversation.media

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.camera.video.VideoRecordEvent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.OutgoingMediaDirs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** The camera reserves a photo output and a video output; only the one it reports is staged, the other is removed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationCameraCaptureKindTest {
    @get:Rule val composeRule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val camera = FakeCamera()

    private val files = PendingCameraCaptureFiles()

    private val staged = mutableListOf<Uri>()

    private var failures = 0

    private var launch: (() -> Unit)? = null

    @After
    fun tearDown() {
        files.releaseAll()
        listOfNotNull(camera.outputs?.photo, camera.outputs?.video).forEach { output(it).delete() }
    }

    @Test
    fun recordedVideoIsStagedAndThePhotoOutputRemoved() {
        launchCamera()
        val outputs = checkNotNull(camera.outputs)
        write(outputs.video)
        composeRule.runOnIdle { camera.deliver(CameraCaptureKind.Video) }
        composeRule.runOnIdle {
            assertEquals(listOf(outputs.video), staged)
            assertEquals(0, failures)
        }
        assertTrue(checkNotNull(outputs.video.lastPathSegment).endsWith(".mp4"))
        assertTrue(output(outputs.video).exists())
        assertFalse(output(outputs.photo).exists())
    }

    @Test
    fun photoIsStagedAndTheVideoOutputRemoved() {
        launchCamera()
        val outputs = checkNotNull(camera.outputs)
        write(outputs.photo)
        composeRule.runOnIdle { camera.deliver(CameraCaptureKind.Photo) }
        composeRule.runOnIdle { assertEquals(listOf(outputs.photo), staged) }
        assertTrue(checkNotNull(outputs.photo.lastPathSegment).endsWith(".jpg"))
        assertFalse(output(outputs.video).exists())
    }

    @Test
    fun closingTheCameraRemovesBothOutputs() {
        launchCamera()
        val outputs = checkNotNull(camera.outputs)
        composeRule.runOnIdle { camera.deliver(null) }
        composeRule.runOnIdle {
            assertEquals(emptyList<Uri>(), staged)
            assertEquals(0, failures)
        }
        assertFalse(output(outputs.photo).exists())
        assertFalse(output(outputs.video).exists())
    }

    @Test
    fun anEmptyReportedOutputFailsAndRemovesBoth() {
        launchCamera()
        val outputs = checkNotNull(camera.outputs)
        composeRule.runOnIdle { camera.deliver(CameraCaptureKind.Video) }
        composeRule.runOnIdle {
            assertEquals(emptyList<Uri>(), staged)
            assertEquals(1, failures)
        }
        assertFalse(output(outputs.photo).exists())
        assertFalse(output(outputs.video).exists())
    }

    private fun launchCamera() {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalActivityResultRegistryOwner provides camera,
                LocalPendingCameraCaptureFiles provides files,
            ) {
                launch =
                    rememberConversationCameraCapture(
                        origin = "account:group",
                        onCaptured = { uri -> staged.add(uri) },
                        onFailure = { failures++ },
                        isCurrent = { true },
                        onRejected = {},
                    )
            }
        }
        composeRule.runOnIdle { checkNotNull(launch).invoke() }
        composeRule.waitForIdle()
    }

    private fun write(uri: Uri) {
        context.contentResolver.openOutputStream(uri)!!.use { it.write(byteArrayOf(1, 2, 3)) }
    }

    private val cameraDir get() = OutgoingMediaDirs.camera(context.noBackupFilesDir)

    private fun output(uri: Uri): File = File(cameraDir, "${uri.lastPathSegment}")

    @Test
    fun captureRotationFollowsHowThePhoneIsHeld() {
        val expected =
            mapOf(
                0 to Surface.ROTATION_0,
                44 to Surface.ROTATION_0,
                45 to Surface.ROTATION_270,
                90 to Surface.ROTATION_270,
                134 to Surface.ROTATION_270,
                135 to Surface.ROTATION_180,
                224 to Surface.ROTATION_180,
                225 to Surface.ROTATION_90,
                270 to Surface.ROTATION_90,
                314 to Surface.ROTATION_90,
                315 to Surface.ROTATION_0,
                359 to Surface.ROTATION_0,
            )
        expected.forEach { (degrees, rotation) -> assertEquals("$degrees°", rotation, captureRotationFor(degrees)) }
    }

    @Test
    fun anUnknownAngleGivesNoRotation() {
        assertNull(captureRotationFor(OrientationEventListener.ORIENTATION_UNKNOWN))
    }

    /** Finished, size- or length-limited, and camera-closed recordings keep their video; failures do not. */
    @Test
    fun onlyRecordingsThatWroteTheirFramesAreUsable() {
        listOf(
            VideoRecordEvent.Finalize.ERROR_NONE,
            VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED,
            VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED,
            VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE,
        ).forEach { assertTrue("error $it", finalizedRecordingIsUsable(it)) }
        listOf(
            VideoRecordEvent.Finalize.ERROR_UNKNOWN,
            VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE,
            VideoRecordEvent.Finalize.ERROR_INVALID_OUTPUT_OPTIONS,
            VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED,
            VideoRecordEvent.Finalize.ERROR_RECORDER_ERROR,
            VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA,
            VideoRecordEvent.Finalize.ERROR_RECORDING_GARBAGE_COLLECTED,
        ).forEach { assertFalse("error $it", finalizedRecordingIsUsable(it)) }
    }

    @Test
    fun theScreenStaysOnOnlyWhileRecording() {
        var recording by mutableStateOf(false)
        var shown by mutableStateOf(true)
        lateinit var view: View
        composeRule.setContent {
            view = LocalView.current
            if (shown) KeepScreenOnWhile(recording)
        }
        composeRule.runOnIdle { assertFalse(view.keepScreenOn) }
        recording = true
        composeRule.runOnIdle { assertTrue(view.keepScreenOn) }
        recording = false
        composeRule.runOnIdle { assertFalse(view.keepScreenOn) }
        recording = true
        composeRule.runOnIdle { assertTrue(view.keepScreenOn) }
        shown = false
        composeRule.runOnIdle { assertFalse(view.keepScreenOn) }
    }

    private val contract = CaptureConversationMedia()

    private val outputs =
        CameraOutputs(photo = Uri.parse("content://camera/photo.jpg"), video = Uri.parse("content://camera/video.mp4"))

    @Test
    fun launchOpensTheInAppCameraWithBothOutputs() {
        val intent = contract.createIntent(context, outputs)
        assertEquals(ConversationCameraActivity::class.java.name, intent.component?.className)
        assertEquals(outputs, CaptureConversationMedia.outputs(intent))
    }

    @Test
    fun aLaunchMissingAnOutputHasNone() {
        val photoOnly = Intent().putExtra(CaptureConversationMedia.EXTRA_PHOTO_OUTPUT, outputs.photo)
        assertNull(CaptureConversationMedia.outputs(photoOnly))
    }

    /** Each captured kind round-trips; a cancelled, unnamed or unknown result captures nothing. */
    @Test
    fun onlyACapturedKindIsAResult() {
        CameraCaptureKind.entries.forEach { kind ->
            assertEquals(kind, contract.parseResult(Activity.RESULT_OK, CaptureConversationMedia.result(kind)))
        }
        val photo = CaptureConversationMedia.result(CameraCaptureKind.Photo)
        assertNull(contract.parseResult(Activity.RESULT_CANCELED, photo))
        assertNull(contract.parseResult(Activity.RESULT_OK, null))
        assertNull(contract.parseResult(Activity.RESULT_OK, Intent()))
        val unknown = Intent().putExtra(CaptureConversationMedia.EXTRA_CAPTURED_KIND, "Panorama")
        assertNull(contract.parseResult(Activity.RESULT_OK, unknown))
    }
}

/** Records the camera launch instead of starting the camera, then returns the result a test chooses. */
private class FakeCamera :
    ActivityResultRegistry(),
    ActivityResultRegistryOwner {
    override val activityResultRegistry: ActivityResultRegistry get() = this
    private var requestCode = 0
    var outputs: CameraOutputs? = null

    override fun <I, O> onLaunch(
        requestCode: Int,
        contract: ActivityResultContract<I, O>,
        input: I,
        options: ActivityOptionsCompat?,
    ) {
        this.requestCode = requestCode
        outputs = input as CameraOutputs
    }

    /** Returns [kind] as captured, or closes the camera without capturing when it is null. */
    fun deliver(kind: CameraCaptureKind?) {
        dispatchResult(
            requestCode,
            if (kind != null) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            kind?.let(CaptureConversationMedia::result),
        )
    }
}
