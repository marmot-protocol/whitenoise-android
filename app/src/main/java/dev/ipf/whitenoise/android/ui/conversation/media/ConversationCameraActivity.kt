@file:Suppress("FunctionNaming") // Unit-returning Compose controls follow the app convention.

package dev.ipf.whitenoise.android.ui.conversation.media

import android.Manifest
import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.OrientationEventListener
import android.view.Surface
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.RuntimePolicyHooks
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.applyRecentsScreenshotPolicy
import dev.ipf.whitenoise.android.notifications.isNotificationDeviceLocked
import dev.ipf.whitenoise.android.state.AppLanguageActivity
import dev.ipf.whitenoise.android.state.AppLockController
import dev.ipf.whitenoise.android.state.ChatScreenshotPreferences
import dev.ipf.whitenoise.android.ui.common.releaseSecureFlag
import dev.ipf.whitenoise.android.ui.common.retainSecureFlag
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.Color as ComposeColor

/**
 * The in-app camera a conversation opens for its Camera action: a phone-style camera that takes a photo or, after
 * switching to Video, records one, into the private outputs the launch reserved. It returns the kind it captured
 * through [CaptureConversationMedia]; closing it returns nothing, and a recording in progress is discarded.
 */
class ConversationCameraActivity : AppLanguageActivity() {
    private var secureFlagRetained = false

    /** Keeps the camera preview hidden until foreground App Lock admission is confirmed. */
    internal var cameraAdmitted by mutableStateOf(false)
        private set

    /** Shows the camera over its reserved outputs, or finishes at once when locked or the launch carried none. */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyCameraWindowSecurity()
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        setResult(Activity.RESULT_CANCELED)
        if (shouldBlockForAppLock(requireForegroundAdmission = false)) {
            finish()
            return
        }
        val outputs = CaptureConversationMedia.outputs(intent)
        if (outputs == null) {
            finish()
            return
        }
        cameraAdmitted = !shouldBlockForAppLock(requireForegroundAdmission = true)
        observeAppLockAdmission()
        setContent {
            WhiteNoiseTheme(darkTheme = true) {
                if (cameraAdmitted) {
                    ConversationCameraScreen(
                        outputs = outputs,
                        onCaptured = { kind ->
                            setResult(Activity.RESULT_OK, CaptureConversationMedia.result(kind))
                            finish()
                        },
                        onClose = ::finish,
                        onUnavailable = {
                            Toast.makeText(this, R.string.camera_unavailable, Toast.LENGTH_SHORT).show()
                            finish()
                        },
                        onCaptureFailed = {
                            Toast.makeText(this, R.string.camera_capture_failed, Toast.LENGTH_SHORT).show()
                        },
                    )
                } else {
                    Box(modifier = Modifier.fillMaxSize().background(ComposeColor.Black))
                }
            }
        }
    }

    /** Re-checks App Lock and device lock on resume after post-start foreground admission runs. */
    override fun onResume() {
        super.onResume()
        applyCameraWindowSecurity()
        reconcileAppLockAdmission()
    }

    /** Reconciles camera admission when an off-main App Lock foreground evaluation settles while resumed. */
    private fun observeAppLockAdmission() {
        val appLock = (application as? WhiteNoiseApplication)?.initializedAppState()?.appLock ?: return
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                appLock.admissionRevision.collect { reconcileAppLockAdmission() }
            }
        }
    }

    /** Keeps the preview hidden while App Lock evaluates off-main, then admits or finishes once settled. */
    private fun reconcileAppLockAdmission() {
        val appLock = (application as? WhiteNoiseApplication)?.initializedAppState()?.appLock
        if (!isNotificationDeviceLocked(this) && appLock?.evaluationPending == true) {
            cameraAdmitted = false
            return
        }
        if (shouldBlockForAppLock(requireForegroundAdmission = true)) {
            cameraAdmitted = false
            finish()
            return
        }
        cameraAdmitted = true
    }

    /** Finishes when leaving foreground (except on config changes) so returning routes through MainActivity. */
    override fun onStop() {
        if (!isChangingConfigurations && !isFinishing) finish()
        super.onStop()
    }

    /** Releases the window's FLAG_SECURE reference held for the camera's lifetime. */
    override fun onDestroy() {
        releaseCameraWindowSecurity()
        super.onDestroy()
    }

    /** Matches MainActivity's Recents snapshot and FLAG_SECURE policy for App Lock and chat screenshots. */
    private fun applyCameraWindowSecurity() {
        val appLockRequired = isAppLockRequired()
        val allowChatScreenshots = areChatScreenshotsAllowed()
        applyRecentsScreenshotPolicy(appLockRequired = appLockRequired)
        val requireSecureFlag = appLockRequired || !allowChatScreenshots
        if (requireSecureFlag && !secureFlagRetained) {
            window.retainSecureFlag()
            secureFlagRetained = true
        } else if (!requireSecureFlag && secureFlagRetained) {
            window.releaseSecureFlag()
            secureFlagRetained = false
        }
    }

    /** Releases any FLAG_SECURE reference held for the camera's lifetime. */
    private fun releaseCameraWindowSecurity() {
        if (secureFlagRetained) {
            window.releaseSecureFlag()
            secureFlagRetained = false
        }
    }

    /** Returns whether App Lock is enabled, failing closed from preferences on a cold restore. */
    private fun isAppLockRequired(): Boolean {
        val appState = (application as? WhiteNoiseApplication)?.initializedAppState()
        return appState?.appLock?.required ?: RuntimePolicyHooks.allowThreadDiskReads {
            getSharedPreferences("whitenoise", MODE_PRIVATE)
                .getBoolean(AppLockController.REQUIRE_APP_UNLOCK_KEY, false)
        }
    }

    /** Returns whether chat screenshots are permitted, reading preferences on a cold restore. */
    private fun areChatScreenshotsAllowed(): Boolean {
        val appState = (application as? WhiteNoiseApplication)?.initializedAppState()
        return appState?.allowChatScreenshotsInChats ?: RuntimePolicyHooks.allowThreadDiskReads {
            ChatScreenshotPreferences.readAllowChatScreenshots(this)
        }
    }

    /**
     * Fails closed when the device is locked, App Lock is covering/deciding, or a cold restore needs App Lock.
     * Requiring foreground admission is deferred to [onResume] so unhandled configuration changes can restore
     * foreground evaluation through `onActivityPostStarted` before the camera decides whether to finish.
     */
    private fun shouldBlockForAppLock(requireForegroundAdmission: Boolean): Boolean {
        val appState = (application as? WhiteNoiseApplication)?.initializedAppState()
        return when {
            isNotificationDeviceLocked(this) -> true
            appState != null -> {
                val appLock = appState.appLock
                appLock.screenVisible ||
                    appLock.evaluationPending ||
                    (
                        requireForegroundAdmission &&
                            appLock.required &&
                            appLock.credentialAvailable &&
                            !appLock.foregroundWorkAllowed
                    )
            }
            else ->
                RuntimePolicyHooks.allowThreadDiskReads {
                    getSharedPreferences("whitenoise", MODE_PRIVATE)
                        .getBoolean(AppLockController.REQUIRE_APP_UNLOCK_KEY, false)
                }
        }
    }
}

/**
 * Drives [ConversationCameraContent] with CameraX. The screen starts in Photo mode on the back camera; switching to
 * Video asks once for microphone access and records without sound when it is refused. A capture that writes its
 * output ends the screen with [onCaptured]; one that fails stays on the camera after [onCaptureFailed].
 */
@Composable
internal fun ConversationCameraScreen(
    outputs: CameraOutputs,
    onCaptured: (CameraCaptureKind) -> Unit,
    onClose: () -> Unit,
    onUnavailable: () -> Unit,
    onCaptureFailed: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val controller = remember(outputs) { ConversationCameraController(context, outputs) }
    val session = remember { ConversationCameraSession() }
    var microphoneAllowed by remember { mutableStateOf(hasMicrophoneAccess(context)) }
    var microphoneAsked by rememberSaveable { mutableStateOf(false) }
    val previewView = remember { PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
    val heldRotation = rememberHeldRotation()
    val microphone =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { microphoneAllowed = it }
    DisposableEffect(controller) { onDispose { controller.release() } }
    LaunchedEffect(controller, session.mode, session.front) {
        controller.bind(lifecycleOwner, previewView, session.mode, session.front) {
            if (session.front) session.front = false else onUnavailable()
        }
    }
    BackHandler(onBack = onClose)
    KeepScreenOnWhile(session.recording)
    ConversationCameraContent(
        state = session.uiState(videoWithoutSound = microphoneAsked && !microphoneAllowed),
        onClose = onClose,
        onModeChange = { next ->
            session.mode = next
            if (next == CameraMode.Video && !microphoneAllowed && !microphoneAsked) {
                microphoneAsked = true
                microphone.launch(Manifest.permission.RECORD_AUDIO)
            }
        },
        onShutter = {
            val rotation = heldRotation.value ?: previewView.display?.rotation ?: Surface.ROTATION_0
            controller.pressShutter(session, rotation, onCaptured, onCaptureFailed)
        },
        onSwitchCamera = { session.front = !session.front },
        preview = { AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize()) },
    )
}

/**
 * How the phone is held, as the rotation a capture should carry, whatever the screen's own rotation. With auto-rotate
 * off the screen stays portrait while the phone is sideways. Null until the orientation sensor first reports.
 */
@Composable
private fun rememberHeldRotation(): State<Int?> {
    val context = LocalContext.current
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val rotation = remember { mutableStateOf<Int?>(null) }
    DisposableEffect(context, lifecycle) {
        val listener =
            object : OrientationEventListener(context) {
                override fun onOrientationChanged(orientation: Int) {
                    captureRotationFor(orientation)?.let { rotation.value = it }
                }
            }
        val observer =
            androidx.lifecycle.LifecycleEventObserver { _, event ->
                when (event) {
                    androidx.lifecycle.Lifecycle.Event.ON_RESUME -> listener.enable()
                    androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> listener.disable()
                    else -> Unit
                }
            }
        if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) listener.enable()
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            listener.disable()
        }
    }
    return rotation
}

/** Keeps the screen on while [active], so the screen timing out never stops a recording. */
@Composable
internal fun KeepScreenOnWhile(active: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, active) {
        view.keepScreenOn = active
        onDispose { view.keepScreenOn = false }
    }
}

private const val DEGREES_PER_QUARTER_TURN = 90

/** Capture rotations for a phone turned 0, 90, 180 and 270 degrees clockwise from its natural orientation. */
private val captureRotationsByQuarterTurn =
    intArrayOf(Surface.ROTATION_0, Surface.ROTATION_270, Surface.ROTATION_180, Surface.ROTATION_90)

/**
 * The capture rotation for a phone turned [degrees] clockwise from its natural orientation, to the nearest quarter
 * turn, or null when the angle is unknown, as when the phone lies flat.
 */
internal fun captureRotationFor(degrees: Int): Int? =
    if (degrees == OrientationEventListener.ORIENTATION_UNKNOWN) {
        null
    } else {
        val quarterTurns = (degrees + DEGREES_PER_QUARTER_TURN / 2) / DEGREES_PER_QUARTER_TURN
        captureRotationsByQuarterTurn[quarterTurns % captureRotationsByQuarterTurn.size]
    }

/** The camera screen's own state: the chosen mode and lens, and a photo or recording in progress. */
@Stable
internal class ConversationCameraSession {
    var mode by mutableStateOf(CameraMode.Photo)
    var front by mutableStateOf(false)
    var recording by mutableStateOf(false)
    var recordedSeconds by mutableLongStateOf(0L)
    var busy by mutableStateOf(false)

    /** What the controls show, with the no-sound notice when microphone access was refused. */
    fun uiState(videoWithoutSound: Boolean): ConversationCameraUiState =
        ConversationCameraUiState(
            mode = mode,
            recording = recording,
            recordedSeconds = recordedSeconds,
            busy = busy,
            videoWithoutSound = videoWithoutSound,
        )
}

/**
 * Stops a recording in progress, or takes a photo or starts a recording for [session]'s mode, turned to [rotation].
 * A photo or a finished recording that wrote its output goes to [onCaptured]; a failed one to [onCaptureFailed].
 */
internal fun ConversationCameraController.pressShutter(
    session: ConversationCameraSession,
    rotation: Int,
    onCaptured: (CameraCaptureKind) -> Unit,
    onCaptureFailed: () -> Unit,
) {
    when {
        session.recording -> stopRecording()
        session.mode == CameraMode.Photo -> {
            session.busy = true
            takePhoto(
                rotation,
                onSaved = { onCaptured(CameraCaptureKind.Photo) },
                onError = {
                    session.busy = false
                    onCaptureFailed()
                },
            )
        }
        else -> {
            session.recordedSeconds = 0
            session.recording =
                startRecording(
                    rotation,
                    onSeconds = { session.recordedSeconds = it },
                    onFinished = { outcome ->
                        session.recording = false
                        when (outcome) {
                            CameraRecordingOutcome.Usable -> onCaptured(CameraCaptureKind.Video)
                            CameraRecordingOutcome.Cancelled -> Unit
                            CameraRecordingOutcome.Failed -> onCaptureFailed()
                        }
                    },
                )
            if (!session.recording) onCaptureFailed()
        }
    }
}
