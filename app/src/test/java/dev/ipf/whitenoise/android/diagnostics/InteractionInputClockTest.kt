package dev.ipf.whitenoise.android.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Test

class InteractionInputClockTest {
    @Test
    fun recordsDownAndUpUptimeMillisOnTheMonotonicNanosecondClock() {
        val clock = InteractionInputClock(isActive = { true })

        clock.recordTouch(InteractionInputClock.ACTION_DOWN, eventTimeMillis = 5_000L)
        clock.recordTouch(MOVE, eventTimeMillis = 5_040L)
        clock.recordTouch(InteractionInputClock.ACTION_UP, eventTimeMillis = 5_080L)

        assertEquals(5_080_000_000L, clock.consume(nowNanos = 5_100_000_000L))
    }

    @Test
    fun consumeForgetsTheInputAndRejectsStaleOrFutureTimes() {
        val clock = InteractionInputClock(isActive = { true })

        clock.recordKey(InteractionInputClock.ACTION_UP, eventTimeMillis = 1_000L)
        assertEquals(1_000_000_000L, clock.consume(nowNanos = 1_500_000_000L))
        assertEquals(InteractionInputClock.NONE, clock.consume(nowNanos = 1_500_000_000L))

        clock.recordKey(InteractionInputClock.ACTION_DOWN, eventTimeMillis = 1_000L)
        assertEquals(InteractionInputClock.NONE, clock.consume(nowNanos = 2_000_000_001L))
        clock.recordKey(InteractionInputClock.ACTION_DOWN, eventTimeMillis = 3_000L)
        assertEquals(InteractionInputClock.NONE, clock.consume(nowNanos = 2_000_000_000L))
    }

    @Test
    fun inactiveSessionsRecordNothingAndOnlyTouchUpReachesTheReleaseCallback() {
        var active = false
        val releases = mutableListOf<Long>()
        val clock = InteractionInputClock(isActive = { active }, onPointerUp = releases::add)

        clock.recordTouch(InteractionInputClock.ACTION_UP, eventTimeMillis = 10L)
        assertEquals(InteractionInputClock.NONE, clock.consume(nowNanos = 20_000_000L))

        active = true
        clock.recordTouch(InteractionInputClock.ACTION_DOWN, eventTimeMillis = 10L)
        clock.recordKey(InteractionInputClock.ACTION_UP, eventTimeMillis = 11L)
        clock.recordTouch(InteractionInputClock.ACTION_UP, eventTimeMillis = 12L)

        assertEquals(listOf(12_000_000L), releases)
    }

    private companion object {
        const val MOVE = 2
    }
}
