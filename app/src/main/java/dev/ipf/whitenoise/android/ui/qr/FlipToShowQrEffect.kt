package dev.ipf.whitenoise.android.ui.qr

import android.app.KeyguardManager
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.View
import android.view.inspector.WindowInspector
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.getValue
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

/** About 25 Hz: enough steps to follow a fast flip without using game-rate sampling. */
private const val FLIP_SAMPLING_PERIOD_MICROS = 40_000

internal val LocalManualProfileQrScreens = staticCompositionLocalOf<MutableIntState?> { null }

internal fun Context.hasFlipToShowQrSensor(): Boolean {
    val sensors = getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return false
    return sensors.getDefaultSensor(Sensor.TYPE_GRAVITY) != null ||
        sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
}

/** Presents the current profile above the signed-in route without replacing it. */
@Composable
@Suppress("FunctionNaming")
internal fun FlipToShowQrEffect(
    appState: WhiteNoiseAppState,
    active: () -> Boolean,
) {
    val account = appState.activeAccountRef
    val runtime = appState.runtimeGeneration

    fun eligible(): Boolean =
        appState.phase == AppPhase.Ready &&
            appState.activeAccountRef != null &&
            appState.swipePreferences.state.flipToShowQr &&
            !appState.appLock.screenVisible &&
            !appState.signOutInProgress &&
            !appState.wipeInProgress &&
            active()

    if (!eligible()) return
    var showQr by remember(account, runtime) { mutableStateOf(false) }
    FlipToShowQrListener(
        active = { !showQr && eligible() },
        owner = { appState.activeAccountRef to appState.runtimeGeneration },
        onFlip = { showQr = true },
    )
    if (showQr) {
        FlipToShowQrDialog(appState, onDismiss = { showQr = false }) {
            val sameOwner = appState.activeAccountRef == account && appState.runtimeGeneration == runtime
            showQr && sameOwner && eligible()
        }
    }
}

@Composable
@Suppress("FunctionNaming")
internal fun FlipToShowQrDialog(
    appState: WhiteNoiseAppState,
    onDismiss: () -> Unit,
    isCurrent: () -> Boolean,
) {
    PlaybackDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        rootModifier = { Modifier.exposePerformanceTestTags() },
    ) {
        CompositionLocalProvider(LocalManualProfileQrScreens provides null) {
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
    val currentActive by rememberUpdatedState(active)
    val currentOwner by rememberUpdatedState(owner)
    val currentOtherAppWindow by rememberUpdatedState(hasOtherFocusedAppWindow)
    // Discard a partial flip on root focus changes, even when no samples arrive during the change.
    DisposableEffect(listening, registeredOwner, context, lifecycle, view, window, rootFocused) {
        val sensors = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        if (!listening || sensors == null) return@DisposableEffect onDispose {}
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val classifier = FlipToShowQrClassifier()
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
                    if (classifier.onSample(event.timestamp, values[0], values[1], values[2])) currentOnFlip()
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

private fun View.hasFocusedAppWindow(): Boolean {
    val displayId = display?.displayId ?: return false
    return WindowInspector.getGlobalWindowViews().any { it.hasWindowFocus() && it.display?.displayId == displayId }
}

private fun SensorManager.registerFlipListener(listener: SensorEventListener) {
    val gravity = getDefaultSensor(Sensor.TYPE_GRAVITY)
    if (gravity != null && registerListener(listener, gravity, FLIP_SAMPLING_PERIOD_MICROS)) return
    getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { registerListener(listener, it, FLIP_SAMPLING_PERIOD_MICROS) }
}
