package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.MotionDurationScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil

private const val DESTINATION_MEASURE_WAIT_MILLIS = 80L

internal object ComposerSendFlightTiming {
    /** Invalid or impractically slow custom scales use the normal presentation without retaining draft ink. */
    fun timeoutMillis(scale: Float): Long? {
        val animationMillis = COMPOSER_SEND_MOTION_MILLIS.toDouble() * scale
        if (!scale.isFinite() || scale < 0f || animationMillis > MAX_SCALED_SEND_MOTION_MILLIS) return null
        return ceil(animationMillis).toLong() + DESTINATION_MEASURE_WAIT_MILLIS
    }

    private const val MAX_SCALED_SEND_MOTION_MILLIS = 10_000L

    /** The animation allowance scales with Compose; the missing-target wait remains at most 80 ms. */
    suspend fun run(
        progress: Animatable<Float, AnimationVector1D>,
        canRender: () -> Boolean,
        hasPaintedLanding: () -> Boolean,
    ) {
        val motionScale = coroutineContext[MotionDurationScale]
        val initialScale = motionScale?.scaleFactor ?: 1f
        val deadline = timeoutMillis(initialScale) ?: return
        val current = { canRender() && (motionScale?.scaleFactor ?: 1f) == initialScale }
        // Admission and final native settlement still share one unscaled 80 ms overhead.
        withTimeoutOrNull(deadline) flightWork@{
            val measured =
                withTimeoutOrNull(DESTINATION_MEASURE_WAIT_MILLIS) {
                    while (!current()) withFrameNanos { }
                    true
                } == true
            if (!measured) return@flightWork
            progress.animateTo(1f, tween(COMPOSER_SEND_MOTION_MILLIS, easing = FastOutSlowInEasing)) {
                if (!current()) throw CancellationException("Send presentation invalidated")
                if (hasPaintedLanding()) throw CancellationException("Accepted copy handed off")
            }
            awaitComposerSendLanding(current, hasPaintedLanding)
        }
    }
}

/** One bounded native-frame settlement wait; no new animation or resettable deadline. */
private suspend fun awaitComposerSendLanding(
    canRender: () -> Boolean,
    hasPaintedLanding: () -> Boolean,
) {
    while (!hasPaintedLanding()) {
        if (!canRender()) throw CancellationException("Send settlement invalidated")
        withFrameNanos { }
    }
}
