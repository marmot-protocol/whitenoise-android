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
    val uprightMaxDegrees: Float = 60f,
    /** Within this many degrees of inverted, use the standard hold. */
    val invertedToleranceDegrees: Float = 35f,
    /** An angled sharing pose is also valid, with a longer hold to distinguish it from a passing turn. */
    val angledInvertedToleranceDegrees: Float = 45f,
    /** Largest sideways gravity share (|x| / g) during the turn, about 44° of roll. */
    val maxTurnSidewaysRatio: Float = 0.7f,
    /** The upright and inverted poses both need to be within 30° of portrait. */
    val maxPortraitSidewaysRatio: Float = 0.5f,
    /** A step larger than this cannot be followed reliably, so the direction is unknown. */
    val maxStepDegrees: Float = 100f,
    /** Time allowed from leaving upright until the inverted pose is reached. */
    val maxTurnMillis: Long = 1_500L,
    /** Time the inverted pose must be held still before the shortcut opens. */
    val dwellMillis: Long = 200L,
    val angledDwellMillis: Long = 320L,
    /**
     * Net movement allowed during the dwell; more restarts it. A turn still faster than this per dwell (30°/s) has not
     * settled, so tipping on through inverted to lay the phone face down never counts.
     */
    val holdWobbleDegrees: Float = 6f,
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
    private var holdStartNanos = NO_TIME
    private var holdPitch = 0f
    private var holdX = 0f
    private var holdY = 0f
    private var holdZ = 0f
    private val holdMinDot = cos(Math.toRadians(limits.holdWobbleDegrees.toDouble())).toFloat()

    /** Clears the candidate. The next gesture must start from upright again. */
    fun reset() {
        phase = Phase.Disarmed
        lastTimestampNanos = NO_TIME
        turnStartNanos = NO_TIME
        holdStartNanos = NO_TIME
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
        val invertedMin = INVERTED_DEGREES - limits.angledInvertedToleranceDegrees
        val invertedMax = INVERTED_DEGREES + limits.angledInvertedToleranceDegrees
        val late = timestampNanos - turnStartNanos > limits.maxTurnMillis * NANOS_PER_MILLI
        when {
            phase != Phase.Holding && late -> phase = Phase.Disarmed
            turnedDegrees > invertedMax -> phase = Phase.Disarmed
            turnedDegrees >= invertedMin && abs(x) <= limits.maxPortraitSidewaysRatio -> {
                // Gravity vectors capture sideways motion. Track pitch as well because roll reduces its vector change.
                val holdDot = x * holdX + y * holdY + z * holdZ
                val pitchMoved = abs(turnedDegrees - holdPitch) > limits.holdWobbleDegrees
                if (phase != Phase.Holding || pitchMoved || holdDot < holdMinDot) {
                    phase = Phase.Holding
                    holdStartNanos = timestampNanos
                    holdPitch = turnedDegrees
                    holdX = x
                    holdY = y
                    holdZ = z
                }
                val nearInverted = abs(holdPitch - INVERTED_DEGREES) <= limits.invertedToleranceDegrees
                val dwellMillis = if (nearInverted) limits.dwellMillis else limits.angledDwellMillis
                if (timestampNanos - holdStartNanos >= dwellMillis * NANOS_PER_MILLI) {
                    phase = Phase.Fired
                    return true
                }
            }
            else -> phase = if (late) Phase.Disarmed else Phase.Turning
        }
        return false
    }

    private fun disarmUnlessFired() {
        if (phase != Phase.Fired) phase = Phase.Disarmed
    }

    private companion object {
        const val NO_TIME = Long.MIN_VALUE
        const val NANOS_PER_MILLI = 1_000_000L
        const val INVERTED_DEGREES = 180f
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
