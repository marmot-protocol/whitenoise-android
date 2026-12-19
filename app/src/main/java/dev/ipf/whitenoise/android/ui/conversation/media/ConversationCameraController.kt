package dev.ipf.whitenoise.android.ui.conversation.media

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileDescriptorOutputOptions
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import dev.ipf.whitenoise.android.state.MediaQuality
import java.io.Closeable
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The in-app camera's capture modes: a still photo, or a video recorded until it is stopped. */
internal enum class CameraMode {
    Photo,
    Video,
}

/** Terminal outcome of a camera video recording delivered to [ConversationCameraController.startRecording]. */
internal enum class CameraRecordingOutcome {
    /** Recording finalized with a usable video clip. */
    Usable,

    /** User stopped recording before capture began; no clip was written and no error occurred. */
    Cancelled,

    /** Recording failed to open, start, or finalize a usable clip. */
    Failed,
}

/**
 * Binds CameraX for one camera screen and writes each capture into the private output [outputs] reserved for it.
 * Each mode binds only the use cases it needs, so every device that can preview can also capture. Main-thread only;
 * [release] unbinds this screen's use cases, never another camera screen's, and discards a recording in progress.
 */
internal class ConversationCameraController(
    private val context: Context,
    private val outputs: CameraOutputs,
    private val ioExecutor: Executor = defaultCameraIoExecutor,
) {
    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private var provider: ProcessCameraProvider? = null
    private var bound: Array<UseCase> = emptyArray()
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var recordingOutput: ParcelFileDescriptor? = null
    private var startingRecording = false
    private var discardRecording = false
    private var bindGeneration = 0L
    private var released = false

    /**
     * Binds the preview and [mode]'s capture use case to [owner] on the front or back camera. [onUnavailable] runs
     * when the camera cannot be opened, for example when [front] asks for a camera the device does not have.
     */
    fun bind(
        owner: LifecycleOwner,
        previewView: PreviewView,
        mode: CameraMode,
        front: Boolean,
        onUnavailable: () -> Unit,
    ) {
        val generation = ++bindGeneration
        imageCapture = null
        videoCapture = null
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener(
            {
                val cameraProvider = runCatching { future.get() }.getOrNull()
                when {
                    released || bindGeneration != generation -> Unit
                    cameraProvider == null -> onUnavailable()
                    mode == CameraMode.Photo ->
                        bindUseCases(cameraProvider, owner, previewView, mode, front, null, onUnavailable)
                    else ->
                        ioExecutor.execute {
                            val quality = resolveCameraMediaQuality(context)
                            mainExecutor.execute {
                                if (!released && bindGeneration == generation) {
                                    bindUseCases(
                                        cameraProvider,
                                        owner,
                                        previewView,
                                        mode,
                                        front,
                                        quality,
                                        onUnavailable,
                                    )
                                }
                            }
                        }
                }
            },
            mainExecutor,
        )
    }

    /** Unbinds this screen's earlier use cases, then binds the preview with the one capture use case [mode] needs. */
    @Suppress("LongParameterList")
    private fun bindUseCases(
        cameraProvider: ProcessCameraProvider,
        owner: LifecycleOwner,
        previewView: PreviewView,
        mode: CameraMode,
        front: Boolean,
        videoQuality: MediaQuality?,
        onUnavailable: () -> Unit,
    ) {
        provider = cameraProvider
        val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val capture =
            when (mode) {
                CameraMode.Photo -> {
                    videoCapture = null
                    ImageCapture
                        .Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                        .build()
                        .also { imageCapture = it }
                }
                CameraMode.Video -> {
                    imageCapture = null
                    VideoCapture
                        .withOutput(buildCameraVideoRecorder(videoQuality ?: MediaQuality.DEFAULT))
                        .also { videoCapture = it }
                }
            }
        val selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        runCatching {
            cameraProvider.unbind(*bound)
            bound = emptyArray()
            cameraProvider.bindToLifecycle(owner, selector, preview, capture)
            bound = arrayOf(preview, capture)
        }.onFailure {
            imageCapture = null
            videoCapture = null
            onUnavailable()
        }
    }

    /** Writes one photo into the photo output, opening and closing the output stream off Main. */
    fun takePhoto(
        rotation: Int,
        onSaved: () -> Unit,
        onError: () -> Unit,
    ) {
        val capture = imageCapture
        if (capture == null || released) {
            onError()
            return
        }
        ioExecutor.execute {
            val stream = runCatching { context.contentResolver.openOutputStream(outputs.photo, "wt") }.getOrNull()
            mainExecutor.execute {
                if (released || imageCapture !== capture || stream == null) {
                    stream?.let { closeOffMain(it) }
                    if (!released) onError()
                    return@execute
                }
                capture.targetRotation = rotation
                capture.takePicture(
                    ImageCapture.OutputFileOptions.Builder(stream).build(),
                    mainExecutor,
                    object : ImageCapture.OnImageSavedCallback {
                        /** Closes the photo output stream off Main before signaling capture success. */
                        override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                            closeOffMain(stream) { if (!released) onSaved() }
                        }

                        /** Closes the photo output stream off Main before signaling capture failure. */
                        override fun onError(exception: ImageCaptureException) {
                            closeOffMain(stream) { if (!released) onError() }
                        }
                    },
                )
            }
        }
    }

    /**
     * Records into the video output, opening and closing its descriptor off Main and capturing sound
     * only when microphone access is granted. Returns false when recording cannot start.
     */
    fun startRecording(
        rotation: Int,
        onSeconds: (Long) -> Unit,
        onFinished: (CameraRecordingOutcome) -> Unit,
    ): Boolean {
        val capture = videoCapture?.takeIf { recording == null && !startingRecording && !released } ?: return false
        startingRecording = true
        discardRecording = false
        ioExecutor.execute {
            val output = runCatching { context.contentResolver.openFileDescriptor(outputs.video, "rwt") }.getOrNull()
            mainExecutor.execute {
                startingRecording = false
                beginPreparedRecording(capture, output, rotation, onSeconds, onFinished)
            }
        }
        return true
    }

    /** Starts CameraX recording for [output] if still current, else closes [output] off Main. */
    private fun beginPreparedRecording(
        capture: VideoCapture<Recorder>,
        output: ParcelFileDescriptor?,
        rotation: Int,
        onSeconds: (Long) -> Unit,
        onFinished: (CameraRecordingOutcome) -> Unit,
    ) {
        if (released) {
            output?.let { closeOffMain(it) }
            return
        }
        val cancelledByUser = discardRecording
        if (cancelledByUser) discardRecording = false
        if (cancelledByUser || videoCapture !== capture || output == null) {
            val outcome = if (cancelledByUser) CameraRecordingOutcome.Cancelled else CameraRecordingOutcome.Failed
            finishUnstartedRecording(output, outcome, onFinished)
            return
        }
        startPreparedRecording(capture, output, rotation, onSeconds, onFinished)
    }

    /** Reports an unstarted recording outcome, closing [output] off Main first when present. */
    private fun finishUnstartedRecording(
        output: ParcelFileDescriptor?,
        outcome: CameraRecordingOutcome,
        onFinished: (CameraRecordingOutcome) -> Unit,
    ) {
        if (output != null) {
            closeOffMain(output) { if (!released) onFinished(outcome) }
        } else {
            onFinished(outcome)
        }
    }

    /** Configures and starts CameraX recording into [output], closing [output] cleanly if startup throws. */
    @SuppressLint("MissingPermission") // Sound is enabled only after the RECORD_AUDIO check below.
    private fun startPreparedRecording(
        capture: VideoCapture<Recorder>,
        output: ParcelFileDescriptor,
        rotation: Int,
        onSeconds: (Long) -> Unit,
        onFinished: (CameraRecordingOutcome) -> Unit,
    ) {
        capture.targetRotation = rotation
        recordingOutput = output
        val started =
            runCatching {
                val options = FileDescriptorOutputOptions.Builder(output).setFileSizeLimit(MAX_RECORDING_BYTES).build()
                val pending = capture.output.prepareRecording(context, options)
                if (hasMicrophoneAccess(context)) pending.withAudioEnabled()
                pending.start(mainExecutor) { event ->
                    when (event) {
                        is VideoRecordEvent.Status ->
                            onSeconds(TimeUnit.NANOSECONDS.toSeconds(event.recordingStats.recordedDurationNanos))
                        is VideoRecordEvent.Finalize -> finishRecording(event, onFinished)
                        else -> Unit
                    }
                }
            }.getOrNull()
        if (started == null) {
            recordingOutput = null
            closeOffMain(output) { if (!released) onFinished(CameraRecordingOutcome.Failed) }
        } else {
            recording = started
        }
    }

    /** Closes the finished recording's output off Main and reports the outcome once the FD closes. */
    private fun finishRecording(
        event: VideoRecordEvent.Finalize,
        onFinished: (CameraRecordingOutcome) -> Unit,
    ) {
        recording = null
        val output = recordingOutput
        recordingOutput = null
        val shouldNotify = !discardRecording && !released
        val outcome =
            if (finalizedRecordingIsUsable(event.error)) {
                CameraRecordingOutcome.Usable
            } else {
                CameraRecordingOutcome.Failed
            }
        if (output != null) {
            closeOffMain(output) { if (shouldNotify && !released) onFinished(outcome) }
        } else if (shouldNotify) {
            onFinished(outcome)
        }
    }

    /** Stops the recording in progress; its result arrives through [startRecording]'s `onFinished`. */
    fun stopRecording() {
        if (startingRecording) discardRecording = true
        recording?.stop()
    }

    /** Unbinds the camera and discards any recording in progress. Later callbacks are ignored. */
    fun release() {
        released = true
        bindGeneration++
        discardRecording = true
        recording?.stop()
        runCatching { provider?.unbind(*bound) }
        bound = emptyArray()
        provider = null
        imageCapture = null
        videoCapture = null
    }

    /** Closes [resource] on [ioExecutor] and optionally posts [onClosed] back to Main. */
    private fun closeOffMain(
        resource: Closeable,
        onClosed: (() -> Unit)? = null,
    ) {
        ioExecutor.execute {
            runCatching { resource.close() }
            onClosed?.let { callback -> mainExecutor.execute { callback() } }
        }
    }

    private companion object {
        val defaultCameraIoExecutor: Executor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "camera-io").apply { isDaemon = true }
            }
    }
}

/** The largest file a conversation can send. A recording stops there, and what it recorded is still usable. */
private const val MAX_RECORDING_BYTES = FILE_BACKED_ATTACHMENT_MAX_BYTES

/**
 * Whether a recording finalized with [error] left a video worth sending. One that reached the size or length limit,
 * or whose camera closed underneath it, as when the app leaves the screen, still holds everything recorded until
 * then. A recording the user closed is discarded before this is asked.
 */
internal fun finalizedRecordingIsUsable(error: Int): Boolean =
    error == VideoRecordEvent.Finalize.ERROR_NONE ||
        error == VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED ||
        error == VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED ||
        error == VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE

/** Whether the app may record sound with a video. */
internal fun hasMicrophoneAccess(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
