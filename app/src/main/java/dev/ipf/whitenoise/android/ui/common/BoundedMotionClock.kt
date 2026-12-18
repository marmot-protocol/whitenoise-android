package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.MonotonicFrameClock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

private const val TRANSITION_STEP_NANOS = 22_000_000L
private const val TRANSITION_EXTENSION_NANOS = 64_000_000L

/**
 * Keep a late measure from consuming the opening of a transition. Scope the adjusted time to
 * one animation. The caller still gets exactly one tick per frame and the system duration scale.
 */
internal suspend fun withTransitionClock(animate: suspend () -> Unit) {
    val clock = coroutineContext[MonotonicFrameClock]
    if (clock == null || clock is BoundedMotionClock) {
        animate()
    } else {
        withContext(BoundedMotionClock(clock, TRANSITION_STEP_NANOS, TRANSITION_EXTENSION_NANOS)) { animate() }
    }
}

/** Limit catch-up in the steep part of a spring or tween, with a fixed budget across all frames. */
internal class BoundedMotionClock(
    private val display: MonotonicFrameClock,
    private val stepNanos: Long = STEP_NANOS,
    private val maxExtensionNanos: Long = MAX_EXTENSION_NANOS,
) : MonotonicFrameClock {
    private var previous: Long? = null
    private var skipped = 0L

    override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R =
        display.withFrameNanos { time ->
            val gap = time - (previous ?: time)
            previous = time
            // Bound the total extension even on a chronically slow device. A resume must still settle.
            val excess = (gap - stepNanos).coerceAtLeast(0L)
            skipped = (skipped + excess).coerceAtMost(maxExtensionNanos)
            onFrame(time - skipped)
        }

    private companion object {
        const val STEP_NANOS = 17_000_000L
        const val MAX_EXTENSION_NANOS = 96_000_000L
    }
}
