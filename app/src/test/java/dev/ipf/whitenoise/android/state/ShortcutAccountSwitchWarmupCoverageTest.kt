package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.notifications.NotificationScenario
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Automatic shortcut refills stay bounded and yield to foreground notification work. */
@OptIn(ExperimentalCoroutinesApi::class)
class ShortcutAccountSwitchWarmupCoverageTest {
    /** A burst before admission shares the first deadline; a burst during the read requests one follow-up. */
    @Test
    fun burstsShareTheFirstDeadlineAndOneFollowUp() =
        runTest {
            val cache = ShortcutAccountSwitchWarmCache(refills = ShortcutRefillQueue { testScheduler.currentTime })
            val finishFirstRead = CompletableDeferred<Unit>()
            val firstRequest = CompletableDeferred<Unit>()
            var reads = 0
            val request = {
                cache.refills.request(this, ACCOUNT_B, delayMs = IDLE_MS) {
                    if (++reads == 1) {
                        firstRequest.complete(Unit)
                        finishFirstRead.await()
                    }
                }
            }

            request()
            testScheduler.advanceTimeBy(1_499L)
            repeat(10) { request() }
            testScheduler.runCurrent()
            assertEquals(0, reads)
            testScheduler.advanceTimeBy(1L)
            testScheduler.runCurrent()
            assertEquals(1, reads)

            firstRequest.await()
            repeat(10) { request() }
            testScheduler.advanceTimeBy(3_000L)
            assertEquals(1, reads)
            finishFirstRead.complete(Unit)
            testScheduler.advanceUntilIdle()
            assertEquals(2, reads)
        }

    /** Clearing at a foreground loss or lock erases pending work and allows a new owned request after return. */
    @Test
    fun clearCancelsPendingWorkAndAllowsAReplacement() =
        runTest {
            val cache = ShortcutAccountSwitchWarmCache(refills = ShortcutRefillQueue { testScheduler.currentTime })
            var reads = 0

            cache.refills.request(this, ACCOUNT_B, delayMs = IDLE_MS) { reads += 1 }
            cache.clear()
            testScheduler.advanceUntilIdle()
            assertEquals(0, reads)
            cache.refills.request(this, ACCOUNT_B, delayMs = IDLE_MS) { reads += 1 }
            testScheduler.advanceUntilIdle()
            assertEquals(1, reads)
        }

    /** Messages spaced further apart than a read share later reads, and the last one is always read. */
    @Test
    fun spacedChangesKeepTheReadGapAndReadTheLastChange() =
        runTest {
            val traffic = Traffic(this)
            repeat(5) {
                traffic.change(ACCOUNT_B)
                testScheduler.advanceTimeBy(2_500L)
            }
            testScheduler.advanceUntilIdle()

            assertEquals(listOf(ACCOUNT_B to 1_500L, ACCOUNT_B to 11_500L), traffic.reads)
        }

    /** Endless traffic is read once per gap: neither for every message nor postponed until it stops. */
    @Test
    fun endlessTrafficIsReadOncePerGap() =
        runTest {
            val traffic = Traffic(this)
            repeat(400) {
                traffic.change(ACCOUNT_B)
                testScheduler.advanceTimeBy(100L)
            }

            assertEquals(listOf(1_500L, 11_500L, 21_500L, 31_500L), traffic.reads.map { it.second })
        }

    /** After a quiet time a single change waits only the idle delay. */
    @Test
    fun aChangeAfterAQuietTimeHasNoAddedDelay() =
        runTest {
            val traffic = Traffic(this)
            traffic.change(ACCOUNT_B)
            testScheduler.advanceTimeBy(1_500L + SHORTCUT_CHANGE_READ_GAP_MS)
            traffic.change(ACCOUNT_B)
            testScheduler.advanceUntilIdle()

            assertEquals(listOf(ACCOUNT_B to 1_500L, ACCOUNT_B to 13_000L), traffic.reads)
        }

    /** One busy account neither delays another account's refill nor is read again with it. */
    @Test
    fun accountsKeepSeparateGaps() =
        runTest {
            val traffic = Traffic(this)
            traffic.change(ACCOUNT_B)
            testScheduler.advanceTimeBy(2_500L)
            traffic.change(ACCOUNT_B)
            testScheduler.advanceTimeBy(1_000L)
            traffic.change(ACCOUNT_C)
            testScheduler.advanceUntilIdle()

            assertEquals(
                listOf(ACCOUNT_B to 1_500L, ACCOUNT_C to 5_000L, ACCOUNT_B to 11_500L),
                traffic.reads,
            )
        }

    /** Returning to the app or finishing a switch shortens the longer wait of a busy account. */
    @Test
    fun aShortRequestShortensAWaitingRefill() =
        runTest {
            val traffic = Traffic(this)
            traffic.change(ACCOUNT_B)
            testScheduler.advanceTimeBy(2_500L)
            traffic.change(ACCOUNT_B)
            testScheduler.advanceTimeBy(500L)
            traffic.request(ACCOUNT_B, IDLE_MS)
            testScheduler.advanceUntilIdle()

            assertEquals(listOf(ACCOUNT_B to 1_500L, ACCOUNT_B to 4_500L), traffic.reads)
        }

    /** A change that arrives while the refill waits for catch-up is covered by that read and keeps the gap. */
    @Test
    fun aChangeBeforeADelayedReadIsCoveredByThatRead() =
        runTest {
            val catchUp = CompletableDeferred<Unit>()
            val traffic = Traffic(this, awaitTurn = catchUp::await)
            traffic.change(ACCOUNT_B)
            testScheduler.advanceTimeBy(3_000L)
            traffic.change(ACCOUNT_B)
            testScheduler.advanceTimeBy(3_000L)
            catchUp.complete(Unit)
            testScheduler.advanceTimeBy(100L)
            traffic.change(ACCOUNT_B)
            testScheduler.advanceUntilIdle()

            assertEquals(listOf(ACCOUNT_B to 6_000L, ACCOUNT_B to 16_000L), traffic.reads)
        }

    /** Leaving the app or removing an account drops the waiting refill. */
    @Test
    fun clearAndAccountRemovalDropTheWaitingRefill() =
        removals.forEach { remove ->
            runTest {
                val traffic = trafficWithAWaitingRefill()
                traffic.cache.remove()
                testScheduler.advanceUntilIdle()

                assertEquals(listOf(ACCOUNT_B to 1_500L), traffic.reads)
            }
        }

    /** An account that comes back is not held to the gap it had before. */
    @Test
    fun clearAndAccountRemovalForgetTheGap() =
        removals.forEach { remove ->
            runTest {
                val traffic = trafficWithAWaitingRefill()
                traffic.cache.remove()
                traffic.change(ACCOUNT_B)
                testScheduler.advanceUntilIdle()

                assertEquals(listOf(ACCOUNT_B to 1_500L, ACCOUNT_B to 4_000L), traffic.reads)
            }
        }

    private val removals =
        listOf<ShortcutAccountSwitchWarmCache.() -> Unit>({ clear() }, { retainOnly(setOf(ACCOUNT_C)) })

    /** Reads account B at 1.5 s and leaves its next refill waiting for the gap at 2.5 s. */
    private fun TestScope.trafficWithAWaitingRefill() =
        Traffic(this).apply {
            change(ACCOUNT_B)
            testScheduler.advanceTimeBy(2_500L)
            change(ACCOUNT_B)
        }

    /** Shortcut reads queued before foreground maintenance await its catch-up and a newer notification route. */
    @Test
    fun refillYieldsToForegroundCatchUpAndNewerNotificationRoute() =
        runTest {
            val target = NotificationScenario.target(accountRef = "account-b", groupIdHex = "aa".repeat(32))
            val coordinator = NotificationOpenPriorityCoordinator()
            val cache = ShortcutAccountSwitchWarmCache(refills = ShortcutRefillQueue { testScheduler.currentTime })
            val finishCatchUp = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            coordinator.beginRoute(requestId = 1L, target = target, stageColdStart = false)
            cache.refills.request(this, ACCOUNT_B, delayMs = 0L) {
                coordinator.awaitShortcutWarmupPriority()
                events += "shortcut"
            }
            testScheduler.runCurrent()
            coordinator.runOrDeferForegroundMaintenance(this, { true }) {
                coordinator.launchForegroundCatchUp(this) {
                    events += "catch-up"
                    finishCatchUp.await()
                }
            }
            testScheduler.runCurrent()
            assertEquals(emptyList<String>(), events)

            coordinator.releaseRoute(requestId = 1L)
            testScheduler.runCurrent()
            assertEquals(listOf("catch-up"), events)
            coordinator.beginRoute(requestId = 2L, target = target, stageColdStart = false)
            finishCatchUp.complete(Unit)
            testScheduler.runCurrent()
            assertEquals(listOf("catch-up"), events)

            coordinator.releaseRoute(requestId = 2L)
            testScheduler.runCurrent()
            assertEquals(listOf("catch-up", "shortcut"), events)
        }

    /** Drives the cache in virtual time as the app does and records when each account is read. */
    private class Traffic(
        private val scope: TestScope,
        private val awaitTurn: suspend () -> Unit = {},
    ) {
        val cache = ShortcutAccountSwitchWarmCache(refills = ShortcutRefillQueue { scope.testScheduler.currentTime })
        val reads = mutableListOf<Pair<String, Long>>()

        /** A message arrives for [accountRef]. */
        fun change(accountRef: String) = request(accountRef, cache.refills.delayAfterChange(accountRef, IDLE_MS))

        /** Asks for a refill of [accountRef] after [delayMs], as a foreground return does. */
        fun request(
            accountRef: String,
            delayMs: Long,
        ) = cache.refills.request(scope, accountRef, delayMs) {
            awaitTurn()
            cache.refills.noteRead(it)
            reads += it to scope.testScheduler.currentTime
        }
    }

    private companion object {
        const val ACCOUNT_B = "account-b"
        const val ACCOUNT_C = "account-c"
        const val IDLE_MS = 1_500L
    }
}
