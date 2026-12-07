package dev.ipf.whitenoise.android.notifications

import dev.ipf.whitenoise.android.state.postBeforeNotificationEnrichment
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test


/**
 * Push-wake wiring in the foreground service and AppState that no behavior test reaches yet. Start decisions are
 * owned by ForegroundStartDecisionTest and NotificationRuntimeBootstrapDecisionTest, durable wake recording by
 * PushWakeRecoveryCoordinatorTest, the drain waiter by NotificationPushDrainTest, marker acknowledgement by
 * NotificationPushWakeCatchUpTest and first-post ordering by NotificationStartupOrderingTest.
 */
class NotificationPushWakeDrainCoverageTest {
    /** The push wake lock outlasts the drain, bootstrap and native-push sync budgets together. */
    @Test
    fun pushWakeLockTimeoutCoversDrainBootstrapAndNativePushSyncBudgets() {
        assertEquals(30_000L, pushWakeLockTimeoutMs())
        assertEquals(35_000L, pushWakeLockTimeoutMs(pushDrainTimeoutMs = 10_000L, bootstrapBudgetMs = 5_000L, nativePushSyncBudgetMs = 20_000L))
    }

    /** The first post is written before optional enrichment is scheduled, and enrichment finishes after it. */
    @Test
    fun firstNotificationPostsBeforeOptionalEnrichmentIsScheduled() =
        runBlocking {
            val calls = mutableListOf<String>()
            var pendingResolver: (suspend () -> Unit)? = null

            val posted =
                postBeforeNotificationEnrichment(
                    post = {
                        calls += "post"
                        true
                    },
                    scheduleEnrichment = {
                        calls += "schedule-enrichment"
                        pendingResolver = { calls += "resolver-finished" }
                    },
                )

            assertTrue(posted)
            assertEquals(listOf("post", "schedule-enrichment"), calls)
            checkNotNull(pendingResolver).invoke()
            assertEquals(listOf("post", "schedule-enrichment", "resolver-finished"), calls)
        }

    /** A rejected first post schedules no enrichment. */
    @Test
    fun rejectedInitialPostDoesNotScheduleEnrichment() =
        runBlocking {
            var scheduled = false

            val posted =
                postBeforeNotificationEnrichment(
                    post = { false },
                    scheduleEnrichment = {
                        scheduled = true
                    },
                )

            assertEquals(false, posted)
            assertEquals(false, scheduled)
        }
}
