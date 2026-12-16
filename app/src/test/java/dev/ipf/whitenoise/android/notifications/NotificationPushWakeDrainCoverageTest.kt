package dev.ipf.whitenoise.android.notifications

import android.app.Service
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.postBeforeNotificationEnrichment
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private const val STATE_DIR = "src/main/java/dev/ipf/whitenoise/android/state"
private const val SERVICE_PATH =
    "src/main/java/dev/ipf/whitenoise/android/notifications/NotificationStreamForegroundService.kt"

/**
 * Push-wake wiring in the foreground service and AppState that no behavior test reaches yet. Start decisions are
 * owned by ForegroundStartDecisionTest and NotificationRuntimeBootstrapDecisionTest, durable wake recording by
 * PushWakeRecoveryCoordinatorTest, the drain waiter by NotificationPushDrainTest, marker acknowledgement by
 * NotificationPushWakeCatchUpTest and first-post ordering by NotificationStartupOrderingTest.
 */
class NotificationPushWakeDrainCoverageTest {
    /** A push-wake start runs the drain-awaiting attempt while the bootstrap holds the wake lock. */
    @Test
    fun pushWakeStartHoldsTheWakeLockAcrossTheDrainAwaitingAttempt() {
        val service = serviceFunctionBody("startNotificationRuntimeForTrigger")
        assertTrue(
            "push wake starts must await one notification drain before releasing their wakelock",
            "trigger == ForegroundStartTrigger.PushWake" in service &&
                "appState.runPushWakeRecoveryAttempt()" in service &&
                "appState.ensureNotificationRuntimeStarted()" in service,
        )
        val source = appModuleSource(SERVICE_PATH)
        val attemptStart = source.indexOf("private suspend fun superviseRuntimeAttempt(")
        require(attemptStart >= 0) { "Missing superviseRuntimeAttempt" }
        val attemptEnd = source.indexOf("private suspend fun drainPendingNativePushRegistrationSync(", attemptStart)
        require(attemptEnd > attemptStart) { "Missing function after superviseRuntimeAttempt" }
        assertTrue(
            "bootstrap branch must call the drain-aware runtime start before releasing the wake lock",
            Regex(
                """val\s+wakeLock\s*=\s*acquirePushWakeLockIfNeeded\(trigger\).*""" +
                    """startNotificationRuntimeForTrigger\(appState,\s*trigger\).*""" +
                    """finally\s*\{\s*releaseWakeLock\(wakeLock\)""",
                RegexOption.DOT_MATCHES_ALL,
            ).containsMatchIn(source.substring(attemptStart, attemptEnd)),
        )
    }

    /** The push wake lock outlasts the drain, bootstrap and native-push sync budgets together. */
    @Test
    fun pushWakeLockTimeoutCoversDrainBootstrapAndNativePushSyncBudgets() {
        assertEquals(30_000L, pushWakeLockTimeoutMs())
        assertEquals(
            35_000L,
            pushWakeLockTimeoutMs(
                pushDrainTimeoutMs = 10_000L,
                bootstrapBudgetMs = 5_000L,
                nativePushSyncBudgetMs = 20_000L,
            ),
        )
    }

    /** Processing a notification update signals the AppState push-wake drain. */
    @Test
    fun notificationUpdateProcessingSignalsThePushDrain() {
        assertTrue(
            "notification update processing must signal push-wake drain completion",
            "signalNotificationDrain()" in appStateFunctionBody("schedulePostNotificationMaintenance") &&
                "notificationDrainSignals.tryEmit(notificationDrainSequence.incrementAndGet())" in
                notificationContentSource(),
        )
    }

    /** The first post is written before optional enrichment is scheduled, and enrichment finishes after it. */
    @Test
    fun firstNotificationPostsBeforeOptionalEnrichmentIsScheduled() =
        runTest {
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
        runTest {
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

    /** One service run owns one bootstrap: a duplicate start folds its push wake into the running one. */
    @Test
    fun duplicateStartsShareOneBootstrapOwner() {
        val onStart = serviceFunctionBody("onStartCommand")
        assertEquals(
            "only the BootstrapAndKeep branch may launch a service-owned bootstrap",
            1,
            Regex("serviceScope\\.launch").findAll(onStart).count(),
        )
        assertTrue(
            "queued push wakes must be folded into the active bootstrap instead of launching waiters",
            "pendingPushWakeGeneration" in onStart && "KeepRunningExistingBootstrap" in onStart,
        )
    }

    /** A warm PushWake keeps START_STICKY while it owns the wake; only NativePushSync uses START_NOT_STICKY. */
    @Test
    fun warmPushWakeKeepsStickyRestartWhileNativePushSyncUsesNotSticky() {
        val onStart = serviceFunctionBody("onStartCommand")
        assertTrue(
            "onStartCommand must delegate its restart mode to foregroundStartReturnMode",
            "return foregroundStartReturnMode(" in onStart,
        )
        assertEquals(
            "warm PushWake must stay START_STICKY so process death mid-drain still triggers recovery",
            Service.START_STICKY,
            foregroundStartReturnMode(
                syncNativePushRegistrationRequested = false,
                trigger = ForegroundStartTrigger.PushWake,
                pendingUserOwnedStart = false,
                backgroundConnectionEnabled = false,
            ),
        )
        assertEquals(
            "native-push sync one-shot may use START_NOT_STICKY when Keep Connected is off",
            Service.START_NOT_STICKY,
            foregroundStartReturnMode(
                syncNativePushRegistrationRequested = true,
                trigger = ForegroundStartTrigger.SystemWake,
                pendingUserOwnedStart = false,
                backgroundConnectionEnabled = false,
            ),
        )
    }

    /** A rejected foreground push-wake start releases its connection and schedules durable catch-up off main. */
    @Test
    fun rejectedForegroundServicePushWakeSchedulesDurableCatchUp() {
        val onStart = serviceFunctionBody("onStartCommand")
        val recordAfterStop = serviceFunctionBody("recordPendingPushWakeCatchUpAfterStop")
        assertTrue(
            "onStartCommand must release connection synchronously before scheduling durable catch-up",
            "foreground.releaseConnection(startId)" in onStart &&
                "recordPendingPushWakeCatchUpAfterStop()" in onStart &&
                "recordPendingPushWakeCatchUp(applicationContext)" !in onStart,
        )
        assertTrue(
            "rejected push-wake starts must schedule their persisted marker off-main on the application scope",
            "applicationScope.launch(Dispatchers.IO)" in recordAfterStop &&
                "PushWakeRecoveryScheduler.schedule(applicationContext)" in recordAfterStop,
        )
    }

    /** Exhausted push wakes cannot bypass queued non-push commands or skip terminal capability-fallback teardown. */
    @Test
    fun pushWakeExhaustionRoutesThroughBootstrapDecisionAndNotifiesUnavailableOnTerminalFailure() {
        val bootstrap = serviceFunctionBody("runSupervisedBootstrap")
        assertTrue(
            "runSupervisedBootstrap must select each round's trigger through attemptTriggerForBootstrapRound",
            "attemptTriggerForBootstrapRound(" in bootstrap,
        )
        val outcome = serviceFunctionBody("handleSupervisionOutcome")
        assertTrue(
            "handleSupervisionOutcome must pass Keep Connected and capability-fallback state into bootstrap decisions",
            "backgroundConnectionEnabled = appState.backgroundConnectionEnabled" in outcome &&
                "pendingCapabilityFallback = capabilityFallbackRequests.hasPendingRequest" in outcome,
        )
        assertTrue(
            "handleSupervisionOutcome must apply decision state and catch-up scheduling without an early return",
            "completedPushWakeGeneration = decision.completedPushWakeGeneration" in outcome &&
                "pendingUserOwnedStart = decision.pendingUserOwnedStart" in outcome &&
                "if (decision.recordPendingPushWakeCatchUp) recordPendingPushWakeCatchUpAfterStop()" in outcome &&
                "return NotificationRuntimeBootstrapAction.Finish" !in outcome,
        )
        assertTrue(
            "terminal exhaustion must notify capability-fallback unavailability and release the connection",
            "decision.action != NotificationRuntimeBootstrapAction.Continue" in outcome &&
                "capabilityFallbackRequests.onRuntimeUnavailable()" in outcome &&
                "foreground.releaseConnection(attemptedStartId)" in outcome,
        )
    }

    /** The independent drain defers to network recovery and its exhausted circuit, and runs single-flight. */
    @Test
    fun independentDrainDefersToNetworkRecovery() {
        val appState = appModuleSource("$STATE_DIR/AppState.kt")
        val pushWakeRecovery = appModuleSource("$STATE_DIR/PushWakeRecoveryController.kt")
        val schedule = pushWakeRecovery.functionBody("schedulePendingPushWakeCatchUpDrain")
        assertTrue(
            "connectivity callbacks must defer push-wake drain while reconnect owns receiver readiness",
            "host.networkRecoveryActive" in schedule &&
                "notificationPushWakeRecoveryCircuit.allowsIndependentDrain" in schedule &&
                "notificationPushWakeRecoveryCircuit.claimIndependentDrain" in schedule &&
                "pushWakeCatchUpDrainJob.startIfInactive" in schedule,
        )
        assertTrue(
            "recovery attempts, exhaustion and completion reach the push-wake drain for their exact generation",
            "pushWakeRecovery.noteNetworkRecoveryAttempt(networkGeneration)" in appState &&
                "notificationPushWakeRecoveryCircuit.noteRecoveryAttempt" in pushWakeRecovery &&
                "pushWakeRecovery.noteNetworkRecoveryExhausted(networkGeneration)" in appState &&
                "notificationPushWakeRecoveryCircuit.noteRecoveryExhausted" in pushWakeRecovery &&
                "onDrainCompleted = { pushWakeRecovery.schedulePendingPushWakeCatchUpDrain() }" in appState,
        )
    }

    private fun serviceFunctionBody(name: String): String = appModuleSource(SERVICE_PATH).functionBody(name)

    /** Reads the named function from AppState or its notification content slice. */
    private fun appStateFunctionBody(functionName: String): String =
        (appModuleSource("$STATE_DIR/AppState.kt") + notificationContentSource()).functionBody(functionName)

    private fun notificationContentSource(): String = appModuleSource("$STATE_DIR/AppStateNotificationContent.kt")
}
