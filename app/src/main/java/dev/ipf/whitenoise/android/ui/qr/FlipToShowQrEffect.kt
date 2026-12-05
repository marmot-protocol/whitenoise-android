package dev.ipf.whitenoise.android.ui.qr

import android.app.KeyguardManager
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.Surface
import android.view.View
import android.view.inspector.WindowInspector
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.PlaybackDialog
import dev.ipf.whitenoise.android.ui.settings.ShareConnectScreen
import dev.ipf.whitenoise.android.ui.testing.exposePerformanceTestTags
import kotlin.math.sqrt

/** About 25 Hz: enough steps to follow a fast flip without using game-rate sampling. */
private const val FLIP_SAMPLING_PERIOD_MICROS = 40_000

private val LocalManualProfileQrScreens = staticCompositionLocalOf<MutableIntState?> { null }

@Composable
@Suppress("FunctionNaming")
internal fun ProvideProfileQrTracking(content: @Composable () -> Unit) {
    val screens = remember { mutableIntStateOf(0) }
    CompositionLocalProvider(LocalManualProfileQrScreens provides screens, content = content)
}

@Composable
internal fun rememberProfileQrScreenActive(
    accountId: String,
    runtime: Int,
): MutableState<Boolean> {
    val screens = LocalManualProfileQrScreens.current
    val active = remember(accountId, runtime, screens) { mutableStateOf(true) }
    DisposableEffect(active) {
        screens?.let { it.intValue++ }
        onDispose {
            active.value = false
            screens?.let { it.intValue-- }
        }
    }
    return active
}

internal fun Context.hasFlipToShowQrSensor(): Boolean {
    val sensors = getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return false
    return sensors.getDefaultSensor(Sensor.TYPE_GRAVITY) != null ||
        sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
}

private fun WhiteNoiseAppState.canFlipToShowQr(): Boolean =
    phase == AppPhase.Ready &&
        activeAccountRef != null &&
        swipePreferences.state.flipToShowQr &&
        !appLock.screenVisible &&
        !signOutInProgress &&
        !wipeInProgress

/** Presents the current profile above the signed-in route without replacing it. */
@Composable
@Suppress("FunctionNaming")
internal fun FlipToShowQrEffect(
    appState: WhiteNoiseAppState,
    active: () -> Boolean,
) {
    val account = appState.activeAccountRef
    val runtime = appState.runtimeGeneration
    val manualQrScreens = LocalManualProfileQrScreens.current

    fun eligible(): Boolean = appState.canFlipToShowQr() && (manualQrScreens?.intValue ?: 0) == 0 && active()

    if (!eligible()) return
    val view = LocalView.current
    var qrOrientation by remember(account, runtime) { mutableStateOf<FlipToShowQrOrientation?>(null) }
    FlipToShowQrListener(
        active = ::eligible,
        owner = { appState.activeAccountRef to appState.runtimeGeneration },
        onFlip = {
            if (qrOrientation == null) {
                qrOrientation = FlipToShowQrOrientation(inverted = true, displayRotation = view.displayRotation)
            }
        },
        onQrPose =
            qrOrientation?.let {
                { vertical, displayRotation -> qrOrientation = qrOrientation?.update(vertical, displayRotation) }
            },
    )
    qrOrientation?.let { orientation ->
        FlipToShowQrDialog(appState, onDismiss = { qrOrientation = null }, rotation = orientation.rotation) {
            val sameOwner = appState.activeAccountRef == account && appState.runtimeGeneration == runtime
            qrOrientation != null && sameOwner && eligible()
        }
    }
}

@Composable
@Suppress("FunctionNaming")
internal fun FlipToShowQrDialog(
    appState: WhiteNoiseAppState,
    onDismiss: () -> Unit,
    rotation: Int = 0,
    isCurrent: () -> Boolean,
) {
    PlaybackDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        rootModifier = {
            Modifier
                .exposePerformanceTestTags()
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .safeDrawingPadding()
                .orientFlipToShowQr(rotation)
        },
    ) {
        CompositionLocalProvider(
            LocalManualProfileQrScreens provides null,
            LocalProfileQrPopupRotation provides rotation,
        ) {
            ShareConnectScreen(appState = appState, onBack = onDismiss, isCurrent = isCurrent)
        }
    }
}

/**
 * The host must be [active] and resumed. A sample is used only while an app window has focus and [owner] still
 * matches. Leaving the app or changing owner drops the candidate. Samples stay in memory.
 */
@Composable
@Suppress("FunctionNaming")
internal fun FlipToShowQrListener(
    active: () -> Boolean,
    owner: () -> Any?,
    onFlip: () -> Unit,
    hasOtherFocusedAppWindow: (() -> Boolean)? = null,
    onQrPose: ((vertical: Float, displayRotation: Int) -> Unit)? = null,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val resumed = lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.RESUMED)
    val view = LocalView.current
    val window = LocalWindowInfo.current
    val rootFocused = window.isWindowFocused
    val listening = active() && resumed
    val registeredOwner = owner()
    val currentOnFlip by rememberUpdatedState(onFlip)
    val currentQrPose by rememberUpdatedState(onQrPose)
    val currentActive by rememberUpdatedState(active)
    val currentOwner by rememberUpdatedState(owner)
    val currentOtherAppWindow by rememberUpdatedState(hasOtherFocusedAppWindow)
    // Discard a partial flip on root focus changes, even when no samples arrive during the change.
    DisposableEffect(listening, registeredOwner, context, lifecycle, view, window, rootFocused) {
        val sensors = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        if (!listening || sensors == null) return@DisposableEffect onDispose {}
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val limits = FlipToShowQrThresholds()
        val classifier = FlipToShowQrClassifier(limits)
        val filter = FlipToShowQrAccelerometerFilter()
        val listener =
            object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    // Shell state and focus can change before recomposition replaces this listener.
                    val focused =
                        window.isWindowFocused || (currentOtherAppWindow?.invoke() ?: view.hasFocusedAppWindow())
                    val foreground =
                        focused &&
                            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                            keyguard?.isKeyguardLocked != true
                    if (!foreground || !currentActive() || registeredOwner != currentOwner()) {
                        classifier.reset()
                        filter.reset()
                        return
                    }
                    val values =
                        if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) {
                            filter.gravity(event.timestamp, event.values)
                        } else {
                            event.values
                        }
                    val x = values[0]
                    val y = values[1]
                    val z = values[2]
                    val qrPose = currentQrPose
                    if (qrPose == null) {
                        if (classifier.onSample(event.timestamp, x, y, z)) currentOnFlip()
                    } else {
                        classifier.reset()
                        val gravity = sqrt(x * x + y * y + z * z)
                        if (gravity in limits.minGravity..limits.maxGravity) qrPose(y / gravity, view.displayRotation)
                    }
                }

                override fun onAccuracyChanged(
                    sensor: Sensor,
                    accuracy: Int,
                ) = Unit
            }
        sensors.registerFlipListener(listener)
        onDispose { sensors.unregisterListener(listener) }
    }
}

private val View.displayRotation: Int get() = display?.rotation ?: Surface.ROTATION_0

private fun View.hasFocusedAppWindow(): Boolean {
    val displayId = display?.displayId ?: return false
    return WindowInspector.getGlobalWindowViews().any { it.hasWindowFocus() && it.display?.displayId == displayId }
}

private fun SensorManager.registerFlipListener(listener: SensorEventListener) {
    val gravity = getDefaultSensor(Sensor.TYPE_GRAVITY)
    if (gravity != null && registerListener(listener, gravity, FLIP_SAMPLING_PERIOD_MICROS)) return
    getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { registerListener(listener, it, FLIP_SAMPLING_PERIOD_MICROS) }
}
