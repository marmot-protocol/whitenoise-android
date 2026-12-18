package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.MonotonicFrameClock
import dev.ipf.whitenoise.android.ui.common.BoundedMotionClock
import dev.ipf.whitenoise.android.ui.common.withTransitionClock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Test

class TailScrollClockTest {
    /** Supply one timestamp per real callback. No intermediate frames may be fabricated. */
    private suspend fun replay(vararg deltas: Long): List<Long> {
        var time = 0L
        val display =
            object : MonotonicFrameClock {
                override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R = onFrame(time)
            }
        val clock = BoundedMotionClock(display)
        return deltas.map { delta ->
            time += delta * 1_000_000L
            clock.withFrameNanos { it / 1_000_000L }
        }
    }

    /** Do not change cadence on a healthy 60, 90 or 120 Hz display. */
    @Test
    fun healthyFramesKeepDisplayTime() =
        runTest {
            assertEquals(listOf(0L, 8L, 19L, 35L, 52L), replay(0, 8, 11, 16, 17))
        }

    /** Replay the two initial holds of the keyboard-open jump without spending the gap in one draw. */
    @Test
    fun delayedMeasuresSpreadInitialSpringTravel() =
        runTest {
            assertEquals(listOf(0L, 16L, 33L, 53L, 69L), replay(0, 16, 50, 83, 16))
        }

    /** The spring can still finish as soon as the activity returns from a long suspension. */
    @Test
    fun longGapCannotExtendTheScrollIndefinitely() =
        runTest {
            assertEquals(listOf(0L, 904L, 954L, 970L), replay(0, 1000, 50, 16))
        }

    /** Both the delayed first Edit tick and a second missed draw share one 64 ms budget. */
    @Test
    fun editAndRouteCatchUpOnlyWithinTheirSharedBudget() =
        runTest {
            var now = 0L
            val display =
                object : MonotonicFrameClock {
                    override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R = onFrame(now)
                }
            val ticks = mutableListOf<Long>()
            withContext(display) {
                withTransitionClock {
                    withTransitionClock {
                        val clock = checkNotNull(kotlin.coroutines.coroutineContext[MonotonicFrameClock])
                        for (millis in listOf(0L, 67L, 117L, 133L, 141L, 1_000L)) {
                            now = millis * 1_000_000L
                            ticks += clock.withFrameNanos { it / 1_000_000L }
                        }
                    }
                }
                assertEquals(display, coroutineContext[MonotonicFrameClock])
            }
            assertEquals(listOf(0L, 22L, 53L, 69L, 77L, 936L), ticks)
        }
}
