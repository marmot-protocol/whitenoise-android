package dev.ipf.whitenoise.android.ui.qr

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Initial limits for the forward flip, in device coordinates. They are starting values for physical calibration:
 * pitch 0° is upright portrait, 90° face up and 180° inverted portrait with the screen facing away from the holder.
 */
@Suppress("MagicNumber") // Default limits are documented here for physical calibration.
internal data class FlipToShowQrThresholds(
    /** Upright portrait: from leaning slightly forward to tilted well back towards the holder. */
    val uprightMinDegrees: Float = -35f,
    val uprightMaxDegrees: Float = 75f,
    /** Past face up, the screen is angled toward the person across from the holder. */
    val sharingMinDegrees: Float = 120f,
    val sharingMaxDegrees: Float = 225f,
    /** Largest sideways gravity share (|x| / g) during the turn, about 44° of roll. */
    val maxTurnSidewaysRatio: Float = 0.7f,
    /** The upright and sharing poses both need to be within about 40° of portrait. */
    val maxPortraitSidewaysRatio: Float = 0.64f,
    /** A step larger than this cannot be followed reliably, so the direction is unknown. */
    val maxStepDegrees: Float = 100f,
    /** Time allowed from leaving upright until the inverted pose is reached. */
    val maxTurnMillis: Long = 1_500L,
    /** Time the inverted pose must be held still before the shortcut opens. */
    val dwellMillis: Long = 160L,
    /** Allow hand jitter within the dwell, but require less movement between its endpoints. */
    val holdWobbleDegrees: Float = 9f,
    val settledDriftDegrees: Float = 3.8f,
    /** A longer gap between samples clears a candidate because the motion between them is unknown. */
    val maxSampleGapMillis: Long = 300L,
    /** Readings outside this magnitude are not gravity (sensor fault or free fall) and clear the candidate. */
    val minGravity: Float = 6f,
    val maxGravity: Float = 14f,
)

/**
 * Recognizes a short, continuous forward flip: upright portrait, top edge tipped forward through face up, then held in
 * inverted portrait. Samples are gravity vectors in m/s² with SensorEvent nanosecond timestamps. The classifier keeps
 * only the current candidate; a fresh instance, or one that has fired, needs an upright pose before it can fire.
 */
internal class FlipToShowQrClassifier(
    private val limits: FlipToShowQrThresholds = FlipToShowQrThresholds(),
) {
    private enum class Phase { Disarmed, Upright, Turning, Holding, Fired }

    private var phase = Phase.Disarmed
    private var lastTimestampNanos = NO_TIME
    private var lastPitch = 0f
    private var turnedDegrees = 0f
    private var turnStartNanos = NO_TIME
    private val holdSamples = ArrayDeque<HoldSample>()
    private val holdMinDot = cos(Math.toRadians(limits.holdWobbleDegrees.toDouble())).toFloat()
    private val settledMinDot = cos(Math.toRadians(limits.settledDriftDegrees.toDouble())).toFloat()

    /** Clears the candidate. The next gesture must start from upright again. */
    fun reset() {
        phase = Phase.Disarmed
        lastTimestampNanos = NO_TIME
        turnStartNanos = NO_TIME
        holdSamples.clear()
        turnedDegrees = 0f
    }

    /** Returns true once per completed gesture, on the sample that completes the dwell. */
    @Suppress("CyclomaticComplexMethod", "ReturnCount") // One state machine step over five phases.
    fun onSample(
        timestampNanos: Long,
        x: Float,
        y: Float,
        z: Float,
    ): Boolean {
        val gap = if (lastTimestampNanos == NO_TIME) 0L else timestampNanos - lastTimestampNanos
        val previousUprightNanos = lastTimestampNanos.takeIf { phase == Phase.Upright }
        lastTimestampNanos = timestampNanos
        if (gap < 0L || gap > limits.maxSampleGapMillis * NANOS_PER_MILLI) disarmUnlessFired()

        val gravity = sqrt(x * x + y * y + z * z)
        if (gravity !in limits.minGravity..limits.maxGravity) {
            disarmUnlessFired()
            return false
        }
        val sideways = abs(x) / gravity
        val pitch = Math.toDegrees(atan2(z, y).toDouble()).toFloat()
        val step = wrapDegrees(pitch - lastPitch)
        lastPitch = pitch
        val upright =
            sideways <= limits.maxPortraitSidewaysRatio &&
                pitch >= limits.uprightMinDegrees &&
                pitch <= limits.uprightMaxDegrees

        when (phase) {
            Phase.Disarmed, Phase.Fired -> if (upright) phase = Phase.Upright
            Phase.Upright ->
                if (!upright) {
                    // A forward step can leave the upright range by pitch or by wrist roll.
                    val forward =
                        pitch >= limits.uprightMinDegrees &&
                            step > 0f &&
                            step <= limits.maxStepDegrees &&
                            sideways <= limits.maxTurnSidewaysRatio
                    if (forward) {
                        phase = Phase.Turning
                        turnStartNanos = previousUprightNanos ?: timestampNanos
                        turnedDegrees = pitch
                        return advanceTurn(timestampNanos, x / gravity, y / gravity, z / gravity)
                    }
                    phase = Phase.Disarmed
                }
            Phase.Turning, Phase.Holding -> {
                if (abs(step) > limits.maxStepDegrees || sideways > limits.maxTurnSidewaysRatio) {
                    phase = Phase.Disarmed
                    return false
                }
                turnedDegrees += step
                if (upright || turnedDegrees < limits.uprightMinDegrees) {
                    // Reset once back in portrait or tipped behind the upright starting range.
                    phase = if (upright) Phase.Upright else Phase.Disarmed
                    return false
                }
                return advanceTurn(timestampNanos, x / gravity, y / gravity, z / gravity)
            }
        }
        return false
    }

    /** Moves a forward candidate between turning and holding, and fires once the hold completes. */
    private fun advanceTurn(
        timestampNanos: Long,
        x: Float,
        y: Float,
        z: Float,
    ): Boolean {
        val deadline = turnStartNanos + limits.maxTurnMillis * NANOS_PER_MILLI
        when {
            turnedDegrees > limits.sharingMaxDegrees -> phase = Phase.Disarmed
            turnedDegrees >= limits.sharingMinDegrees && abs(x) <= limits.maxPortraitSidewaysRatio -> {
                if (phase != Phase.Holding) holdSamples.clear()
                phase = Phase.Holding
                val latest = HoldSample(timestampNanos, turnedDegrees, x, y, z)
                holdSamples.addLast(latest)
                // Slide the dwell forward as the phone settles so one last moving sample cannot cost a full dwell.
                val windowStart = timestampNanos - limits.dwellMillis * NANOS_PER_MILLI
                while (holdSamples.size > 1 && holdSamples[1].timestamp <= windowStart) holdSamples.removeFirst()
                val anchor = holdSamples.first()
                if (anchor.timestamp > deadline) {
                    phase = Phase.Disarmed
                } else if (anchor.timestamp <= windowStart && hasSettled(anchor, latest)) {
                    phase = Phase.Fired
                    return true
                }
            }
            else -> phase = if (timestampNanos > deadline) Phase.Disarmed else Phase.Turning
        }
        return false
    }

    // Gravity vectors capture roll as well as pitch. Track pitch separately because roll reduces its vector change.
    private fun hasSettled(
        anchor: HoldSample,
        latest: HoldSample,
    ): Boolean =
        abs(latest.pitch - anchor.pitch) <= limits.settledDriftDegrees &&
            latest.dot(anchor) >= settledMinDot &&
            holdSamples.all { abs(it.pitch - anchor.pitch) <= limits.holdWobbleDegrees && it.dot(anchor) >= holdMinDot }

    private class HoldSample(
        val timestamp: Long,
        val pitch: Float,
        val x: Float,
        val y: Float,
        val z: Float,
    ) {
        fun dot(other: HoldSample): Float = x * other.x + y * other.y + z * other.z
    }

    private fun disarmUnlessFired() {
        if (phase != Phase.Fired) phase = Phase.Disarmed
    }

    private companion object {
        const val NO_TIME = Long.MIN_VALUE
        const val NANOS_PER_MILLI = 1_000_000L
        const val FULL_TURN = 360f
        const val HALF_TURN = 180f

        /** Normalizes a pitch difference to (-180°, 180°] so a step across ±180° keeps its direction. */
        fun wrapDegrees(degrees: Float): Float {
            var wrapped = degrees % FULL_TURN
            if (wrapped > HALF_TURN) wrapped -= FULL_TURN
            if (wrapped <= -HALF_TURN) wrapped += FULL_TURN
            return wrapped
        }
    }
}
