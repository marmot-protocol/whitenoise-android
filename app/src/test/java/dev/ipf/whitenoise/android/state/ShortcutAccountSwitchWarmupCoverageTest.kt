package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.notifications.NotificationScenario
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
            val cache = ShortcutAccountSwitchWarmCache()
            val finishFirstRead = CompletableDeferred<Unit>()
            val firstRequest = CompletableDeferred<Unit>()
            var reads = 0
            val request = {
                cache.requestWarmup(this, delayMs = 1_500L) {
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
            val cache = ShortcutAccountSwitchWarmCache()
            var reads = 0

            cache.requestWarmup(this, delayMs = 1_500L) { reads += 1 }
            cache.clear()
            testScheduler.advanceUntilIdle()
            assertEquals(0, reads)
            cache.requestWarmup(this, delayMs = 1_500L) { reads += 1 }
            testScheduler.advanceUntilIdle()
            assertEquals(1, reads)
        }

    /** Shortcut reads queued before foreground maintenance await its catch-up and a newer notification route. */
    @Test
    fun refillYieldsToForegroundCatchUpAndNewerNotificationRoute() =
        runTest {
            val target = NotificationScenario.target(accountRef = "account-b", groupIdHex = "aa".repeat(32))
            val coordinator = NotificationOpenPriorityCoordinator()
            val cache = ShortcutAccountSwitchWarmCache()
            val finishCatchUp = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            coordinator.beginRoute(requestId = 1L, target = target, stageColdStart = false)
            cache.requestWarmup(this, delayMs = 0L) {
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
}
