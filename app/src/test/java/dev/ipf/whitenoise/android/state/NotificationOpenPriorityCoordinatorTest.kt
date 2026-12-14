package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.notifications.NotificationScenario
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Notification-open priority follows the newest tap and drops a cold-start hint that a share or link replaced. */
class NotificationOpenPriorityCoordinatorTest {
    private val target = NotificationScenario.target(accountRef = "account-b", groupIdHex = "aa".repeat(32))

    /** A second tap keeps deferred maintenance waiting for its own first frame, not the replaced tap's release. */
    @Test
    fun newerTapKeepsDeferredMaintenanceUntilItsOwnRelease() =
        runTest {
            val coordinator = NotificationOpenPriorityCoordinator(maxDeferMs = 1_500L)
            val scope = TestScope(StandardTestDispatcher(testScheduler))
            var runs = 0
            coordinator.beginRoute(requestId = 1L, target = target, stageColdStart = false)
            coordinator.runOrDeferForegroundMaintenance(scope, { true }) { runs += 1 }

            coordinator.beginRoute(requestId = 2L, target = target, stageColdStart = false)
            testScheduler.runCurrent()
            assertEquals("replacing the tap must not release maintenance", 0, runs)

            coordinator.releaseRoute(requestId = 2L)
            testScheduler.runCurrent()
            assertEquals(1, runs)
        }

    /** A chain of taps cannot hold maintenance past the original deadline. */
    @Test
    fun followedGatesStillHonourTheOriginalDeadline() =
        runTest {
            val coordinator = NotificationOpenPriorityCoordinator(maxDeferMs = 1_500L)
            val scope = TestScope(StandardTestDispatcher(testScheduler))
            var runs = 0
            coordinator.beginRoute(requestId = 1L, target = target, stageColdStart = false)
            coordinator.runOrDeferForegroundMaintenance(scope, { true }) { runs += 1 }
            testScheduler.advanceTimeBy(1_000L)
            coordinator.beginRoute(requestId = 2L, target = target, stageColdStart = false)
            testScheduler.advanceTimeBy(499L)
            testScheduler.runCurrent()
            assertEquals(0, runs)

            testScheduler.advanceTimeBy(2L)
            testScheduler.runCurrent()
            assertEquals(1, runs)
        }

    /** A share or link replacing a newer, still-unarmed tap releases maintenance at once instead of at the cap. */
    @Test
    fun supersedingShareReleasesTheNewerTapsGate() =
        runTest {
            val coordinator = NotificationOpenPriorityCoordinator(maxDeferMs = 1_500L)
            val scope = TestScope(StandardTestDispatcher(testScheduler))
            var runs = 0
            coordinator.beginRoute(requestId = 1L, target = target, stageColdStart = false)
            coordinator.runOrDeferForegroundMaintenance(scope, { true }) { runs += 1 }
            coordinator.beginRoute(requestId = 2L, target = target, stageColdStart = true)
            // The router retires only the armed request, so this release targets the replaced tap and is a no-op.
            coordinator.releaseRoute(requestId = 1L)
            testScheduler.runCurrent()
            assertEquals(0, runs)

            coordinator.supersedeTap(pendingRequestId = 2L)
            testScheduler.runCurrent()

            assertEquals("maintenance must not wait out the cap", 1, runs)
            assertNull(coordinator.consumeColdStartTarget())
        }

    /** A link after the shell acknowledged the tap keeps priority while that conversation is still loading. */
    @Test
    fun supersedingAnAcknowledgedTapKeepsItsGate() =
        runTest {
            val coordinator = NotificationOpenPriorityCoordinator(maxDeferMs = 1_500L)
            val scope = TestScope(StandardTestDispatcher(testScheduler))
            var runs = 0
            coordinator.beginRoute(requestId = 1L, target = target, stageColdStart = false)
            coordinator.runOrDeferForegroundMaintenance(scope, { true }) { runs += 1 }

            coordinator.supersedeTap(pendingRequestId = null)
            testScheduler.runCurrent()
            assertEquals(0, runs)

            coordinator.releaseRoute(requestId = 1L)
            testScheduler.runCurrent()
            assertEquals(1, runs)
        }

    /** Clearing the staged hint makes cold-start bootstrap fall back to normal account restoration. */
    @Test
    fun clearedColdStartHintIsNotConsumed() {
        val coordinator = NotificationOpenPriorityCoordinator()
        coordinator.beginRoute(requestId = 1L, target = target, stageColdStart = true)
        assertTrue(coordinator.hasEligibleColdStartMessageTarget(false, false, false))

        coordinator.supersedeTap(pendingRequestId = null)

        assertFalse(coordinator.hasEligibleColdStartMessageTarget(false, false, false))
        assertNull(coordinator.consumeColdStartTarget())
    }
}
