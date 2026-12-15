package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.MonotonicFrameClock
import kotlinx.coroutines.test.runTest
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
        val clock = TailScrollClock(display)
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
            assertEquals(listOf(0L, 16L, 38L, 60L, 76L), replay(0, 16, 50, 83, 16))
        }

    /** The spring can still finish as soon as the activity returns from a long suspension. */
    @Test
    fun longGapCannotExtendTheScrollIndefinitely() =
        runTest {
            assertEquals(listOf(0L, 904L, 954L, 970L), replay(0, 1000, 50, 16))
        }
}
