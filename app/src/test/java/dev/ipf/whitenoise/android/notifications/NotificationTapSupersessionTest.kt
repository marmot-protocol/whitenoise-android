package dev.ipf.whitenoise.android.notifications

import dev.ipf.whitenoise.android.state.NotificationOpenPriorityCoordinator
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A newer route retires notification-open priority only for a tap the shell has not acknowledged yet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NotificationTapSupersessionTest {
    private val tap = NotificationScenario.target(accountRef = "account-b", groupIdHex = "bb".repeat(32))

    /** A link replacing a pending tap names that tap's request, so its gate can be released. */
    @Test
    fun linkReplacingAPendingTapNamesIt() {
        val inbound = NotificationInboundState()
        val tapped = inbound.route(tap, null, null, null, null)

        val routing = inbound.route(null, null, LINK, null, null)

        assertEquals(tapped.notificationRequestId, routing.supersededTap)
    }

    /** Once the shell acknowledged the tap, a link leaves the loading conversation's priority alone. */
    @Test
    fun linkAfterAcknowledgementNamesNoTap() {
        val inbound = NotificationInboundState()
        val tapped = inbound.route(tap, null, null, null, null)
        inbound.settleNotificationTap(tap, tapped.notificationRequestId)

        assertNull(inbound.route(null, null, LINK, null, null).supersededTap)
    }

    /** A newer tap keeps its own gate, so the replaced tap is not named for release. */
    @Test
    fun newerTapNamesNoSupersededTap() {
        val inbound = NotificationInboundState()
        inbound.route(tap, null, null, null, null)

        assertNull(inbound.route(tap, null, null, null, null).supersededTap)
    }

    /** A sign-in alert, chooser, update or held pin tap releases an unacknowledged tap at once, not at the cap. */
    @Test
    fun bypassingRouteReleasesThePendingTapsGate() =
        runTest {
            val inbound = NotificationInboundState()
            val priority = NotificationOpenPriorityCoordinator(maxDeferMs = 1_500L)
            val scope = TestScope(StandardTestDispatcher(testScheduler))
            var runs = 0
            val tapped = inbound.route(tap, null, null, null, null)
            priority.beginRoute(tapped.notificationRequestId, tap, stageColdStart = true)
            priority.runOrDeferForegroundMaintenance(scope, { true }) { runs += 1 }

            inbound.supersedeTap(priority)
            testScheduler.runCurrent()

            assertEquals(1, runs)
            assertNull(priority.consumeColdStartTarget())
        }

    /** A bypassing route after acknowledgement drops the cold-start hint but keeps the loading chat's gate. */
    @Test
    fun bypassingRouteAfterAcknowledgementKeepsTheGate() =
        runTest {
            val inbound = NotificationInboundState()
            val priority = NotificationOpenPriorityCoordinator(maxDeferMs = 1_500L)
            val scope = TestScope(StandardTestDispatcher(testScheduler))
            var runs = 0
            val tapped = inbound.route(tap, null, null, null, null)
            priority.beginRoute(tapped.notificationRequestId, tap, stageColdStart = true)
            priority.runOrDeferForegroundMaintenance(scope, { true }) { runs += 1 }
            inbound.settleNotificationTap(tap, tapped.notificationRequestId)

            inbound.supersedeTap(priority)
            testScheduler.runCurrent()

            assertEquals(0, runs)
            assertNull(priority.consumeColdStartTarget())
        }

    private companion object {
        const val LINK = "whitenoise://profile/npub1supersede"
    }
}
