package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.MotionDurationScale
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil
import kotlin.math.roundToInt
import androidx.compose.ui.util.lerp as lerpFloat

internal const val EDIT_DEFAULT_IME_HEIGHT_RATIO = 0.35f
internal const val EDIT_SURFACE_ALIGN_TOLERANCE_PX = 2f
private const val EDIT_PHASE1_PRIMARY_PROGRESS = 0.35f
private const val EDIT_PHASE1_PRIMARY_MILLIS = 220
private const val EDIT_PHASE1_CREEP_PROGRESS = 0.52f
private const val EDIT_PHASE1_CREEP_MILLIS = 680
private const val EDIT_IME_WAKE_TIMEOUT_MILLIS = 900L
private const val EDIT_IME_SETTLE_TIMEOUT_MILLIS = 560L
private const val EDIT_IME_COUPLED_CAP_PROGRESS = 0.94f
private const val EDIT_IME_CHASE_SPAN_NANOS = 160_000_000f
private const val EDIT_MIN_MOTION_SCALE = 0.1f
private const val EDIT_MIN_FRAME_PROGRESS_STEP = 0.02f
private const val EDIT_NEAR_LANDED_REMAINING_PROGRESS = 0.12f
private const val EDIT_SURFACE_REVEAL_MILLIS = 64
private const val EDIT_FALLBACK_SETTLE_MILLIS = 180
private const val EDIT_FAST_FINISH_MIN_MILLIS = 80
private const val EDIT_MAX_SCALED_FLIGHT_MILLIS = 10_000L

/** Live window-inset snapshot driving keyboard-coupled message-edit flight. */
internal data class EditImeMetrics(
    val imeBottomPx: Int,
    val imeTargetBottomPx: Int,
    val navBottomPx: Int,
    val presentedImeBottomPx: Int,
) {
    val alreadyOpen: Boolean
        get() = imeBottomPx > navBottomPx || presentedImeBottomPx > navBottomPx

    val wakeDetected: Boolean
        get() = imeTargetBottomPx > navBottomPx || imeBottomPx > navBottomPx

    val targetLiftPx: Float
        get() = (maxOf(imeTargetBottomPx, imeBottomPx) - navBottomPx).coerceAtLeast(0).toFloat()

    val remainingLiftPx: Float
        get() {
            val applied = maxOf(imeBottomPx, navBottomPx, presentedImeBottomPx)
            return (maxOf(imeTargetBottomPx, imeBottomPx) - applied).coerceAtLeast(0).toFloat()
        }

    val riseFraction: Float
        get() {
            val total = maxOf(imeTargetBottomPx, imeBottomPx).toFloat()
            if (total <= 0f) return 1f
            val current = maxOf(imeBottomPx, presentedImeBottomPx).toFloat()
            return (current / total).coerceIn(0f, 1f)
        }
}

/**
 * Snapshot-backed projection state for one edit flight. Projects the landing target upward while the
 * soft keyboard wakes and rises so the bubble glides straight into the keyboard-open composer instead
 * of diving to the bottom of the screen and bouncing back up, then converges smoothly to zero offset
 * before the flight clears (guaranteeing zero drop-back on handoff).
 */
internal class EditFlightImeState(
    initialPredictedLiftPx: Float,
    internal val imeCoupled: Boolean,
) {
    private val predictedLiftPx = if (imeCoupled) initialPredictedLiftPx.coerceAtLeast(0f) else 0f
    var imeWoken by mutableStateOf(false)
        private set
    private var aligned by mutableStateOf(false)
    var wakeProgress by mutableFloatStateOf(0f)
        private set
    var predictionDeltaPx by mutableFloatStateOf(0f)
        private set
    val fallbackDecay = Animatable(1f)
    val surfaceReveal = Animatable(0f)

    fun onImeWake(
        currentProgress: Float,
        observedTargetLiftPx: Float,
    ) {
        if (imeWoken) return
        wakeProgress = currentProgress.coerceIn(0f, 1f)
        predictionDeltaPx = predictedLiftPx - observedTargetLiftPx
        imeWoken = true
    }

    /** Locks projection offset to zero once live composer bounds align with the settled keyboard. */
    fun lockAligned() {
        aligned = true
    }

    fun effectiveLiftPx(
        metrics: EditImeMetrics,
        progress: Float,
        maxSafeLiftPx: Float,
    ): Float {
        val decay = fallbackDecay.value.coerceIn(0f, 1f)
        val raw =
            when {
                !imeCoupled || aligned || decay <= 0f -> 0f
                !imeWoken -> predictedLiftPx * decay
                else -> {
                    val u =
                        if (wakeProgress >= 1f) {
                            1f
                        } else {
                            ((progress - wakeProgress) / (1f - wakeProgress)).coerceIn(0f, 1f)
                        }
                    (metrics.remainingLiftPx + predictionDeltaPx * (1f - u)) * decay
                }
            }
        return raw.coerceIn(0f, maxSafeLiftPx.coerceAtLeast(0f))
    }

    fun composerSurfaceAlpha(progress: Float): Float =
        if (!imeCoupled) {
            ((progress - EDIT_COMPOSER_REVEAL_START) / EDIT_COMPOSER_REVEAL_SPAN).coerceIn(0f, 1f)
        } else {
            surfaceReveal.value.coerceIn(0f, 1f)
        }

    fun shellAlpha(progress: Float): Float =
        if (!imeCoupled) {
            1f - ((progress - EDIT_SHELL_FADE_START) / EDIT_SHELL_FADE_INTERVAL).coerceIn(0f, 1f)
        } else {
            val reveal = surfaceReveal.value.coerceIn(0f, 1f)
            1f - ((reveal - EDIT_COUPLED_SHELL_FADE_START) / EDIT_COUPLED_SHELL_FADE_SPAN).coerceIn(0f, 1f)
        }
}

private const val EDIT_COUPLED_SHELL_FADE_START = 0.35f
private const val EDIT_COUPLED_SHELL_FADE_SPAN = 0.65f

/**
 * Runs the unified bubble + keyboard edit flight:
 * 1. Launches visible motion on frame 1 (zero startup freeze) toward the projected docked composer.
 * 2. When the soft keyboard wakes, locks the remaining glide 1:1 to the rising IME inset so bubble
 *    and keyboard arrive together, then reveals the aligned composer pill with zero drop-back.
 * 3. If no software keyboard rises within the wake window, smoothly eases the projection back to the
 *    live composer bounds without snapping.
 */
@Suppress("LongParameterList")
internal suspend fun runUnifiedEditFlight(
    progress: Animatable<Float, AnimationVector1D>,
    imeState: EditFlightImeState,
    readMetrics: () -> EditImeMetrics,
    onObservedImeLift: (Float) -> Unit,
) {
    val scale = coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    val scaledBaseMillis = COMPOSER_EDIT_MOTION_MILLIS.toDouble() * scale
    if (!scale.isFinite() || scale <= 0f || scaledBaseMillis > EDIT_MAX_SCALED_FLIGHT_MILLIS) return
    // Let frame 0 (handoff overlay + prefilled composer) commit before starting the flight clock.
    withFrameNanos {}
    if (!imeState.imeCoupled) {
        val deadline = ceil(scaledBaseMillis).toLong() + EDIT_MOTION_DEADLINE_BUFFER_MILLIS
        withTimeoutOrNull(deadline) {
            progress.animateTo(1f, tween(COMPOSER_EDIT_MOTION_MILLIS, easing = FastOutSlowInEasing))
        }
        return
    }
    // Wait one additional frame on the keyboard-coupled path so ComposerBar's focus + IME request
    // IPC completes before the Animatable clock starts rather than skipping ahead on frame 1.
    withFrameNanos {}
    val wakeTimeout = scaledMillis(EDIT_IME_WAKE_TIMEOUT_MILLIS, scale)
    val wokeMetrics = awaitImeWakeDuringLaunch(progress, readMetrics, wakeTimeout)
    if (wokeMetrics != null && wokeMetrics.wakeDetected) {
        val observedLift = wokeMetrics.targetLiftPx
        if (observedLift > 0f) onObservedImeLift(observedLift)
        imeState.onImeWake(progress.value, observedLift)
        trackRisingImeToLanding(progress, imeState, readMetrics, scale)
    } else {
        settleWithoutIme(progress, imeState, scale)
    }
}

private suspend fun awaitImeWakeDuringLaunch(
    progress: Animatable<Float, AnimationVector1D>,
    readMetrics: () -> EditImeMetrics,
    wakeTimeoutMillis: Long,
): EditImeMetrics? =
    coroutineScope {
        val launchJob =
            launch {
                progress.animateTo(
                    EDIT_PHASE1_PRIMARY_PROGRESS,
                    tween(EDIT_PHASE1_PRIMARY_MILLIS, easing = LinearOutSlowInEasing),
                )
                progress.animateTo(
                    EDIT_PHASE1_CREEP_PROGRESS,
                    tween(EDIT_PHASE1_CREEP_MILLIS, easing = LinearEasing),
                )
            }
        try {
            withTimeoutOrNull(wakeTimeoutMillis) {
                snapshotFlow(readMetrics).first { it.wakeDetected }
            }
        } finally {
            launchJob.cancel()
        }
    }

private suspend fun trackRisingImeToLanding(
    progress: Animatable<Float, AnimationVector1D>,
    imeState: EditFlightImeState,
    readMetrics: () -> EditImeMetrics,
    scale: Float,
) {
    val startProgress = progress.value
    val settleBudget = scaledMillis(EDIT_IME_SETTLE_TIMEOUT_MILLIS, scale)
    var settled = false
    withTimeoutOrNull(settleBudget) {
        var lastFrameNanos = withFrameNanos { it }
        var tracking = true
        while (tracking) {
            val metrics = readMetrics()
            if (metrics.remainingLiftPx <= EDIT_SURFACE_ALIGN_TOLERANCE_PX) {
                imeState.lockAligned()
                settled = true
                tracking = false
            } else if (!metrics.wakeDetected) {
                tracking = false
            } else {
                val targetProgress = lerpFloat(startProgress, EDIT_IME_COUPLED_CAP_PROGRESS, metrics.riseFraction)
                val now = withFrameNanos { it }
                val dtNanos = (now - lastFrameNanos).coerceAtLeast(0L).toFloat()
                lastFrameNanos = now
                val maxStep =
                    (dtNanos / (EDIT_IME_CHASE_SPAN_NANOS * scale.coerceAtLeast(EDIT_MIN_MOTION_SCALE)))
                        .coerceAtLeast(EDIT_MIN_FRAME_PROGRESS_STEP)
                val next = targetProgress.coerceAtMost(progress.value + maxStep).coerceAtLeast(progress.value)
                if (next > progress.value) progress.snapTo(next)
            }
        }
    }
    if (settled) {
        finishAlignedLanding(progress, imeState, scale)
    } else {
        settleWithoutIme(progress, imeState, scale)
    }
}

private suspend fun finishAlignedLanding(
    progress: Animatable<Float, AnimationVector1D>,
    imeState: EditFlightImeState,
    scale: Float,
) = coroutineScope {
    val remaining = (1f - progress.value).coerceIn(0f, 1f)
    val finishMillis =
        if (remaining <= EDIT_NEAR_LANDED_REMAINING_PROGRESS) {
            EDIT_SURFACE_REVEAL_MILLIS
        } else {
            (remaining * COMPOSER_EDIT_MOTION_MILLIS).roundToInt().coerceAtLeast(EDIT_FAST_FINISH_MIN_MILLIS)
        }
    val revealDelayMillis = (finishMillis - EDIT_SURFACE_REVEAL_MILLIS).coerceAtLeast(0)
    val deadline = scaledMillis(finishMillis.toLong() + EDIT_MOTION_DEADLINE_BUFFER_MILLIS, scale)
    withTimeoutOrNull(deadline) {
        val moveJob =
            launch {
                progress.animateTo(1f, tween(finishMillis, easing = FastOutSlowInEasing))
            }
        val revealJob =
            launch {
                if (revealDelayMillis > 0) delay(scaledMillis(revealDelayMillis.toLong(), scale))
                imeState.surfaceReveal.animateTo(1f, tween(EDIT_SURFACE_REVEAL_MILLIS, easing = FastOutSlowInEasing))
            }
        moveJob.join()
        revealJob.join()
    }
}

private suspend fun settleWithoutIme(
    progress: Animatable<Float, AnimationVector1D>,
    imeState: EditFlightImeState,
    scale: Float,
) = coroutineScope {
    val deadline = scaledMillis(EDIT_FALLBACK_SETTLE_MILLIS + EDIT_MOTION_DEADLINE_BUFFER_MILLIS, scale)
    withTimeoutOrNull(deadline) {
        val decayJob =
            launch {
                imeState.fallbackDecay.animateTo(0f, tween(EDIT_FALLBACK_SETTLE_MILLIS, easing = FastOutSlowInEasing))
            }
        val moveJob =
            launch {
                progress.animateTo(1f, tween(EDIT_FALLBACK_SETTLE_MILLIS, easing = FastOutSlowInEasing))
            }
        decayJob.join()
        moveJob.join()
        imeState.surfaceReveal.animateTo(1f, tween(EDIT_SURFACE_REVEAL_MILLIS, easing = FastOutSlowInEasing))
    }
}

private fun scaledMillis(
    baseMillis: Long,
    scale: Float,
): Long = ceil(baseMillis.toDouble() * scale).toLong().coerceAtMost(EDIT_MAX_SCALED_FLIGHT_MILLIS)
