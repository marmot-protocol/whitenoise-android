package dev.ipf.whitenoise.android.ui.qr

/** Estimates gravity from acceleration when fused gravity is unavailable. The buffer belongs to one listener. */
internal class FlipToShowQrAccelerometerFilter {
    private val filtered = FloatArray(AXES)
    private var lastTimestamp = NO_SAMPLE

    fun reset() {
        lastTimestamp = NO_SAMPLE
    }

    fun gravity(
        timestamp: Long,
        acceleration: FloatArray,
    ): FloatArray {
        val elapsed = timestamp - lastTimestamp
        if (acceleration.any { !it.isFinite() }) {
            reset()
            return acceleration
        }
        if (lastTimestamp == NO_SAMPLE || elapsed <= 0L || elapsed > MAX_GAP_NANOS) {
            acceleration.copyInto(filtered, endIndex = AXES)
        } else {
            val weight = elapsed.toFloat() / (elapsed + TIME_CONSTANT_NANOS)
            for (axis in filtered.indices) {
                filtered[axis] += weight * (acceleration[axis] - filtered[axis])
            }
        }
        lastTimestamp = timestamp
        return filtered
    }

    private companion object {
        const val AXES = 3
        const val NO_SAMPLE = -1L
        const val TIME_CONSTANT_NANOS = 60_000_000L
        const val MAX_GAP_NANOS = 300_000_000L
    }
}
