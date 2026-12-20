package dev.ipf.whitenoise.android.ui.qr

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import java.util.concurrent.atomic.AtomicReference

/** Process-wide cached gravity/accelerometer handles keyed by [SensorManager] identity to avoid repeated Binder IPC. */
internal class FlipToShowQrSensorCache(
    val manager: SensorManager,
    val gravity: Sensor?,
    val accelerometer: Sensor?,
) {
    val supported: Boolean get() = gravity != null || accelerometer != null
}

private val cachedFlipSensors = AtomicReference<FlipToShowQrSensorCache?>(null)

/** Resolves and caches the flip-to-show-QR sensors once per process [SensorManager] instance. */
internal fun SensorManager.flipToShowQrSensors(): FlipToShowQrSensorCache {
    cachedFlipSensors.get()?.takeIf { it.manager === this }?.let { return it }
    val resolved =
        FlipToShowQrSensorCache(
            manager = this,
            gravity = getDefaultSensor(Sensor.TYPE_GRAVITY),
            accelerometer = getDefaultSensor(Sensor.TYPE_ACCELEROMETER),
        )
    cachedFlipSensors.set(resolved)
    return resolved
}

/** Resolves the process-scoped [SensorManager] via [Context.getApplicationContext]. */
internal fun Context.applicationSensorManager(): SensorManager? {
    val appContext = applicationContext ?: this
    return appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
}

/** Returns the cached flip-sensor support for this process without a Binder lookup, or null if cold. */
internal fun Context.cachedFlipToShowQrSensorSupport(): Boolean? {
    val sensors = applicationSensorManager() ?: return false
    return cachedFlipSensors.get()?.takeIf { it.manager === sensors }?.supported
}

/** Clears the process-wide flip-sensor cache for tests that mutate shadow sensors mid-test. */
internal fun resetFlipToShowQrSensorCacheForTest() {
    cachedFlipSensors.set(null)
}

/** Reports whether this device exposes a gravity or accelerometer sensor, caching the lookup process-wide. */
internal fun Context.hasFlipToShowQrSensor(): Boolean {
    val sensors = applicationSensorManager() ?: return false
    return sensors.flipToShowQrSensors().supported
}
