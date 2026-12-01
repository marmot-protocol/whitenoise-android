package dev.ipf.whitenoise.android.ui.chats

import android.app.KeyguardManager
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/** About 25 Hz: enough steps to follow a fast flip without using game-rate sampling. */
private const val FLIP_SAMPLING_PERIOD_MICROS = 40_000

/** The shortcut uses only the fused gravity sensor; devices without one keep the manual QR route. */
internal fun Context.hasFlipToShowQrSensor(): Boolean =
    (getSystemService(Context.SENSOR_SERVICE) as? SensorManager)?.getDefaultSensor(Sensor.TYPE_GRAVITY) != null

/** Chats entry point: the opt-in, an open profile sheet and the account/runtime owner gate the listener. */
@Composable
@Suppress("FunctionNaming")
internal fun FlipToShowQrEffect(
    active: Boolean,
    appState: WhiteNoiseAppState,
    onFlip: (() -> Unit)?,
) {
    FlipToShowQrListener(
        active = active && appState.swipePreferences.state.flipToShowQr && appState.pendingProfileNpub == null,
        owner = appState.activeAccountRef to appState.runtimeGeneration,
        onFlip = onFlip,
    )
}

/**
 * Listens for the forward flip only while [active] and the host is resumed and focused. Any change of these inputs or of [owner]
 * unregisters the listener and drops the candidate, so a new registration must see an upright pose before it can open
 * the QR again. Samples stay in memory and are never stored.
 */
@Composable
@Suppress("FunctionNaming")
internal fun FlipToShowQrListener(
    active: Boolean,
    owner: Any?,
    onFlip: (() -> Unit)?,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val resumed = lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.RESUMED)
    // The notification shade and system dialogs take window focus without pausing the activity.
    val window = LocalWindowInfo.current
    val focused = window.isWindowFocused
    val listening = active && resumed && focused && onFlip != null
    val currentOnFlip by rememberUpdatedState(onFlip)
    val currentActive by rememberUpdatedState(listening)
    DisposableEffect(listening, owner, context, lifecycle, window) {
        val sensors = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val gravity = sensors?.getDefaultSensor(Sensor.TYPE_GRAVITY)
        if (!listening || sensors == null || gravity == null) return@DisposableEffect onDispose {}
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val classifier = FlipToShowQrClassifier()
        val listener =
            object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    // Focus can drop before the next frame re-keys this effect; a covered screen drops the candidate.
                    if (!window.isWindowFocused) return classifier.reset()
                    val values = event.values
                    if (!classifier.onSample(event.timestamp, values[0], values[1], values[2])) return
                    val unlocked = keyguard?.isKeyguardLocked != true
                    val stillResumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                    if (currentActive && unlocked && stillResumed) currentOnFlip?.invoke()
                }

                override fun onAccuracyChanged(
                    sensor: Sensor,
                    accuracy: Int,
                ) = Unit
            }
        // Without a handler, events arrive on the main looper, where navigation state is owned.
        sensors.registerListener(listener, gravity, FLIP_SAMPLING_PERIOD_MICROS)
        onDispose { sensors.unregisterListener(listener) }
    }
}
