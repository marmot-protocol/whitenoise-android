package dev.ipf.whitenoise.android.notifications

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/** The pacer lets a short burst through and then spaces writes one refill interval apart without dropping any. */
@OptIn(ExperimentalCoroutinesApi::class)
class NotificationPostPacerTest {
    /** A burst up to the capacity is immediate; the writes after it wait one interval each. */
    @Test
    fun burstPassesThenWritesAreSpaced() =
        runTest {
            var now = 1_000L
            val sleeps = mutableListOf<Long>()
            val pacer =
                NotificationPostPacer(
                    refillIntervalMillis = 200L,
                    burstCapacity = 2,
                    nowMillis = { now },
                    sleep = {
                        sleeps += it
                        now += it
                    },
                )

            assertEquals(0L, pacer.awaitSlot())
            assertEquals(0L, pacer.awaitSlot())
            assertEquals(200L, pacer.awaitSlot())
            assertEquals(200L, pacer.awaitSlot())
            assertEquals(listOf(200L, 200L), sleeps)
        }

    /** Tokens come back as time passes, up to the burst capacity and no further. */
    @Test
    fun tokensRefillWithTimeUpToTheCapacity() =
        runTest {
            var now = 0L
            val pacer =
                NotificationPostPacer(
                    refillIntervalMillis = 200L,
                    burstCapacity = 2,
                    nowMillis = { now },
                    sleep = { now += it },
                )

            assertEquals(0L, pacer.awaitSlot())
            assertEquals(0L, pacer.awaitSlot())
            now += 200L
            assertEquals(0L, pacer.awaitSlot())
            assertEquals(200L, pacer.awaitSlot())
            now += 10_000L
            assertEquals(0L, pacer.awaitSlot())
            assertEquals(0L, pacer.awaitSlot())
            assertEquals(200L, pacer.awaitSlot())
        }

    /** Ten first cards go out at once; the update after them still waits, and no longer than the debt limit. */
    @Test
    fun firstCardsNeverWaitAndTheNextUpdateStillDoes() =
        runTest {
            val pacer = productionPacer()

            repeat(10) { pacer.recordUnpaced() }
            assertEquals(0L, currentTime)

            assertEquals(LONGEST_UPDATE_WAIT_MS, pacer.awaitSlot())
            assertEquals(NotificationPostPacer.REFILL_INTERVAL_MILLIS, pacer.awaitSlot())
        }

    /** A large backlog of first cards costs the next update no more than ten of them do. */
    @Test
    fun aLargeBacklogDoesNotLengthenTheWait() =
        runTest {
            val pacer = productionPacer()

            repeat(200) { pacer.recordUnpaced() }

            assertEquals(LONGEST_UPDATE_WAIT_MS, pacer.awaitSlot())
        }

    /** A few first cards use the ordinary burst, so the update after them waits only for what they took. */
    @Test
    fun firstCardsUseTheSameBurstAsUpdates() =
        runTest {
            val pacer = productionPacer()

            repeat(3) { pacer.recordUnpaced() }

            assertEquals(0L, pacer.awaitSlot())
            assertEquals(NotificationPostPacer.REFILL_INTERVAL_MILLIS, pacer.awaitSlot())
        }

    /** First cards that arrive while an update waits push that update back, and later updates keep their turn. */
    @Test
    fun firstCardsDuringAWaitDelayTheWaitingUpdates() =
        runTest {
            val pacer = productionPacer()
            repeat(NotificationPostPacer.BURST_CAPACITY) { pacer.awaitSlot() }
            val written = mutableListOf<Pair<String, Long>>()
            launch {
                pacer.awaitSlot()
                written += "first" to currentTime
            }
            launch {
                pacer.awaitSlot()
                written += "second" to currentTime
            }
            val firstCardsAt = NotificationPostPacer.REFILL_INTERVAL_MILLIS / 2
            delay(firstCardsAt)
            repeat(10) { pacer.recordUnpaced() }
            assertEquals(firstCardsAt, currentTime)
            testScheduler.advanceUntilIdle()

            val first = firstCardsAt + LONGEST_UPDATE_WAIT_MS
            assertEquals(
                listOf("first" to first, "second" to first + NotificationPostPacer.REFILL_INTERVAL_MILLIS),
                written,
            )
        }

    /** A bounded wait counts time spent waiting for an ordinary update holding the turn and never leaks it. */
    @Test
    fun awaitSlotWithinBoundsTurnContentionAndPreservesFairness() =
        runTest {
            val pacer = productionPacer()
            repeat(NotificationPostPacer.BURST_CAPACITY) { pacer.awaitSlot() }
            repeat(10) { pacer.recordUnpaced() }
            var ordinaryDoneAt = -1L
            val ordinary =
                launch {
                    pacer.awaitSlot()
                    ordinaryDoneAt = currentTime
                }
            val bounded = async { pacer.awaitSlotWithin(500L) }
            testScheduler.advanceTimeBy(500L)
            testScheduler.runCurrent()
            assertFalse("bounded wait must expire while ordinary update holds the turn", bounded.await())
            assertEquals(-1L, ordinaryDoneAt)
            testScheduler.advanceUntilIdle()
            ordinary.join()
            assertEquals(LONGEST_UPDATE_WAIT_MS, ordinaryDoneAt)
            assertTrue("subsequent bounded wait succeeds once the turn is released", pacer.awaitSlotWithin(500L))
        }

    /** A bounded waiter resumed inline by releaseTurn observes its granted turn and releases it for later posts. */
    @Test
    fun boundedWaiterResumedInlineReceivesAndReleasesTurn() =
        runBlocking {
            val clock = AtomicLong(0L)
            val holderInSleep = CompletableDeferred<Unit>()
            val releaseHolder = CompletableDeferred<Unit>()
            val pacer =
                NotificationPostPacer(
                    refillIntervalMillis = 10L,
                    burstCapacity = 1,
                    nowMillis = clock::get,
                    sleep = { millis ->
                        when {
                            millis == 10L && holderInSleep.complete(Unit) -> {
                                releaseHolder.await()
                                clock.addAndGet(millis)
                            }
                            millis >= 500L -> {
                                delay(millis)
                                clock.addAndGet(millis)
                            }
                            else -> clock.addAndGet(millis)
                        }
                    },
                )
            pacer.awaitSlot()
            val holder = launch(Dispatchers.Default) { pacer.awaitSlot() }
            withTimeout(5_000L) { holderInSleep.await() }
            val bounded =
                async(Dispatchers.Unconfined) {
                    pacer.awaitSlotWithin(500L)
                }
            releaseHolder.complete(Unit)
            holder.join()
            assertTrue("inline-resumed bounded waiter must observe granted turn", bounded.await())
            assertTrue("turn must be released after inline-resumed waiter finishes", pacer.awaitSlotWithin(500L))
        }

    /** Cancelling awaitSlotWithin while its timer is shutting down after turn handoff still releases the turn. */
    @Test
    fun cancelledBoundedWaiterReleasesGrantedTurn() =
        runBlocking {
            val clock = AtomicLong(0L)
            val holderInSleep = CompletableDeferred<Unit>()
            val releaseHolder = CompletableDeferred<Unit>()
            val timerStarted = CompletableDeferred<Unit>()
            var cancelBounded: () -> Unit = {}
            val pacer =
                NotificationPostPacer(
                    refillIntervalMillis = 10L,
                    burstCapacity = 1,
                    nowMillis = clock::get,
                    sleep = { millis ->
                        when {
                            millis == 10L && holderInSleep.complete(Unit) -> {
                                releaseHolder.await()
                                clock.addAndGet(millis)
                            }
                            millis >= 500L -> {
                                timerStarted.complete(Unit)
                                try {
                                    delay(millis)
                                } finally {
                                    cancelBounded()
                                }
                                clock.addAndGet(millis)
                            }
                            else -> clock.addAndGet(millis)
                        }
                    },
                )
            pacer.awaitSlot()
            val holder = launch(Dispatchers.Default) { pacer.awaitSlot() }
            withTimeout(5_000L) { holderInSleep.await() }
            val bounded = launch(Dispatchers.Default) { pacer.awaitSlotWithin(500L) }
            cancelBounded = { bounded.cancel() }
            withTimeout(5_000L) { timerStarted.await() }
            releaseHolder.complete(Unit)
            holder.join()
            bounded.join()
            assertTrue("turn must remain free after post-grant cancellation", pacer.awaitSlotWithin(500L))
        }

    /**
     * Replays the pacer's timing through the rate estimate Android sheds updates by, with the smoothing of Android
     * 14 and of Android 16. A busy chat's updates run at the paced rate, any number of first cards land at once,
     * and every update after them must still be under five per second.
     */
    @Test
    fun updatesAfterAnyNumberOfFirstCardsStayUnderAndroidsRate() {
        for (smoothing in listOf(0.8, 0.7)) {
            for (firstCards in 1..60) {
                runTest {
                    val pacer = productionPacer()
                    val android = AndroidRateEstimate(smoothing)
                    repeat(30) {
                        pacer.awaitSlot()
                        android.accept(currentTime)
                    }
                    repeat(firstCards) {
                        pacer.recordUnpaced()
                        android.accept(currentTime)
                    }
                    repeat(10) { update ->
                        pacer.awaitSlot()
                        val rate = android.rateAt(currentTime)
                        assertTrue("$smoothing/$firstCards/$update: $rate/s", rate <= ANDROID_UPDATES_PER_SECOND)
                        android.accept(currentTime)
                    }
                }
            }
        }
    }

    /** The production limits on the test's virtual clock. */
    private fun TestScope.productionPacer() = NotificationPostPacer(nowMillis = { currentTime })

    /** Android's smoothed time between accepted notification writes, as its RateEstimator computes it. */
    private class AndroidRateEstimate(
        private val smoothing: Double,
    ) {
        private var interarrivalSeconds = 1_000.0
        private var lastAcceptedAtMillis: Long? = null

        /** The rate Android would see for a write at [now]. */
        fun rateAt(now: Long): Double = 1.0 / estimate(now)

        /** Counts a write Android accepted. */
        fun accept(now: Long) {
            interarrivalSeconds = estimate(now)
            lastAcceptedAtMillis = now
        }

        /** The smoothed seconds between writes if one were counted at [now]. */
        private fun estimate(now: Long): Double {
            val last = lastAcceptedAtMillis ?: return interarrivalSeconds
            val elapsedSeconds = ((now - last) / 1_000.0).coerceAtLeast(0.0005)
            return smoothing * interarrivalSeconds + (1.0 - smoothing) * elapsedSeconds
        }
    }

    private companion object {
        const val ANDROID_UPDATES_PER_SECOND = 5.0

        /** Four owed tokens plus the update's own, at one per refill interval. */
        const val LONGEST_UPDATE_WAIT_MS = 5 * NotificationPostPacer.REFILL_INTERVAL_MILLIS
    }
}
