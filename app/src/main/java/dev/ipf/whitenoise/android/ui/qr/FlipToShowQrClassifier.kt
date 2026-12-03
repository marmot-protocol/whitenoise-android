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
    /** A shallow hold past face up is enough to point the screen toward the person across. */
    val sharingMinDegrees: Float = 104f,
    val sharingMaxDegrees: Float = 225f,
    /** A hold already in progress can briefly drift below the sharing angle. */
    val holdingMinDegrees: Float = 102f,
    /** The reading and finished sharing poses allow about 44° of wrist roll. */
    val maxSidewaysRatio: Float = 0.7f,
    /** Allow about 48° of wrist roll in a turn so a brief excursion does not disarm it. */
    val maxTurnSidewaysRatio: Float = 0.74f,
    /** A step larger than this cannot be followed reliably, so the direction is unknown. */
    val maxStepDegrees: Float = 100f,
    /** Time allowed from leaving upright until the inverted pose is reached. */
    val maxTurnMillis: Long = 1_500L,
    /** Time the inverted pose must be held still before the shortcut opens. */
    val dwellMillis: Long = 160L,
    /** Allow hand jitter within the dwell, but require less movement between its endpoints. */
    val holdWobbleDegrees: Float = 9f,
    val settledDriftDegrees: Float = 3f,
    val settledPitchDriftDegrees: Float = 1.2f,
    /** Near face up, establish a longer hold to distinguish sharing from slowly setting the phone down. */
    val shallowSharingMaxDegrees: Float = 120f,
    val shallowDwellMillis: Long = 215L,
    val shallowReturnDegrees: Float = 2.6f,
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
            sideways <= limits.maxSidewaysRatio &&
                pitch >= limits.uprightMinDegrees &&
                pitch <= limits.uprightMaxDegrees

        when (phase) {
            Phase.Disarmed, Phase.Fired -> if (upright) phase = Phase.Upright
            Phase.Upright ->
                if (!upright) {
                    val forward =
                        pitch > limits.uprightMaxDegrees &&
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
        val sharingPose = turnedDegrees >= limits.sharingMinDegrees && abs(x) <= limits.maxSidewaysRatio
        val continuingHold = phase == Phase.Holding && turnedDegrees >= limits.holdingMinDegrees
        when {
            turnedDegrees > limits.sharingMaxDegrees -> phase = Phase.Disarmed
            sharingPose || continuingHold -> {
                if (phase != Phase.Holding) holdSamples.clear()
                phase = Phase.Holding
                return recordHold(HoldSample(timestampNanos, turnedDegrees, x, y, z), deadline, sharingPose)
            }
            else -> phase = if (timestampNanos > deadline) Phase.Disarmed else Phase.Turning
        }
        return false
    }

    private fun recordHold(
        latest: HoldSample,
        deadline: Long,
        sharingPose: Boolean,
    ): Boolean {
        holdSamples.addLast(latest)
        // Slide the dwell forward as the phone settles so one last moving sample cannot cost a full dwell.
        val shallow =
            holdSamples.first().pitch < limits.shallowSharingMaxDegrees ||
                latest.pitch < limits.shallowSharingMaxDegrees
        val dwellMillis = if (shallow) limits.shallowDwellMillis else limits.dwellMillis
        val windowStart = latest.timestamp - dwellMillis * NANOS_PER_MILLI
        while (holdSamples.size > 1 && holdSamples[1].timestamp <= windowStart) holdSamples.removeFirst()
        val anchor = holdSamples.first()
        if (anchor.timestamp > deadline) {
            phase = Phase.Disarmed
        } else if (sharingPose && anchor.timestamp <= windowStart && hasSettled(anchor, latest, shallow)) {
            phase = Phase.Fired
            return true
        }
        return false
    }

    // Gravity vectors capture roll as well as pitch. Track pitch separately because roll reduces its vector change.
    private fun hasSettled(
        anchor: HoldSample,
        latest: HoldSample,
        shallow: Boolean,
    ): Boolean =
        abs(latest.pitch - anchor.pitch) <= limits.settledDriftDegrees &&
            latest.dot(anchor) >= settledMinDot &&
            holdSamples.all {
                abs(it.pitch - anchor.pitch) <= limits.holdWobbleDegrees && it.dot(anchor) >= holdMinDot
            } &&
            pitchHasSettled(latest, shallow)

    // Compare the average pitch in each half to distinguish a slow turn from isolated jitter at the endpoints.
    private fun pitchHasSettled(
        latest: HoldSample,
        shallow: Boolean,
    ): Boolean {
        val half = holdSamples.size / 2
        val laterStart = holdSamples.size - half
        var pitchDifference = 0f
        for (index in 0 until half) {
            pitchDifference += holdSamples[laterStart + index].pitch - holdSamples[index].pitch
        }
        val littleDrift = abs(pitchDifference) <= limits.settledPitchDriftDegrees * half
        if (shallow) {
            val returnedDegrees = holdSamples.maxOf { it.pitch } - latest.pitch
            return littleDrift && returnedDegrees <= limits.shallowReturnDegrees
        }

        // Deep holds preserve the existing tolerance for hand jitter, but a steady turn still has to stop.
        return littleDrift ||
            (0 until holdSamples.lastIndex).any { index ->
                val step = holdSamples[index + 1].pitch - holdSamples[index].pitch
                step * pitchDifference < 0f
            }
    }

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
