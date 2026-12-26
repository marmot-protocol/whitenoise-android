package dev.ipf.whitenoise.android.notifications

import android.app.Service
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.requiredSection
import dev.ipf.whitenoise.android.state.postBeforeNotificationEnrichment
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private const val STATE_DIR = "src/main/java/dev/ipf/whitenoise/android/state"
private const val SERVICE_PATH =
    "src/main/java/dev/ipf/whitenoise/android/notifications/NotificationStreamForegroundService.kt"
private const val PUSH_SYNC_STORE_PATH =
    "src/main/java/dev/ipf/whitenoise/android/notifications/PushTokenStoreRegistrationSync.kt"
private const val SUPERVISOR_PATH =
    "src/main/java/dev/ipf/whitenoise/android/notifications/NotificationRuntimeSupervisor.kt"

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
        val source = appModuleSource(SERVICE_PATH)
        val service =
            source.requiredSection(
                "private suspend fun startNotificationRuntimeForTrigger(",
                "internal enum class ForegroundStartTrigger",
            )
        assertTrue(
            "push wake starts must await one notification drain before releasing their wakelock",
            "trigger == ForegroundStartTrigger.PushWake" in service &&
                "appState.runPushWakeRecoveryAttempt()" in service &&
                "appState.ensureNotificationRuntimeStarted()" in service,
        )
        val attempt =
            source.requiredSection(
                "private suspend fun superviseRuntimeAttempt(",
                "private suspend fun drainPendingNativePushRegistrationSync(",
            )
        assertTrue(
            "bootstrap branch must call the drain-aware runtime start before releasing the wake lock",
            Regex(
                """val\s+wakeLock\s*=\s*acquirePushWakeLockIfNeeded\(trigger\).*""" +
                    """startNotificationRuntimeForTrigger\(appState,\s*trigger\).*""" +
                    """finally\s*\{\s*releaseWakeLock\(wakeLock\)""",
                RegexOption.DOT_MATCHES_ALL,
            ).containsMatchIn(attempt),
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

    /** Exhausted or deferred push wakes delegate to NotificationBootstrapCoordinator without stranding work. */
    @Test
    fun pushWakeExhaustionRoutesThroughBootstrapCoordinatorAndNotifiesUnavailableOnTerminalFailure() =
        runTest {
            val bootstrap = serviceFunctionBody("runSupervisedBootstrap")
            assertTrue(
                "runSupervisedBootstrap must delegate the bootstrap loop directly to NotificationBootstrapCoordinator",
                "NotificationBootstrapCoordinator(bootstrapHost(appState)).run(" in bootstrap &&
                    "while (" !in bootstrap,
            )
            val host = serviceFunctionBody("bootstrapHost")
            listOf(
                "backgroundConnectionEnabled get() = appState.backgroundConnectionEnabled",
                "capabilityFallbackRequests",
                "durablePushSyncPending()",
                "superviseRuntimeAttempt(appState, trigger)",
                "application.notifyCapabilityFallbackStarted(generations)",
                "application.notifyCapabilityFallbackUnavailable(generations)",
                "nextRound.onRoundStarted()",
                "nextRound.onRoundEnded()",
                "override suspend fun awaitNextStart() = nextRound.await()",
                "appState.notificationDelivery.connectionStalled = stalled",
                "recordPendingPushWakeCatchUpAfterStop()",
                "foreground.releaseConnection(startId)",
            ).forEach { expected ->
                assertTrue("bootstrapHost must wire $expected", expected in host)
            }
            val durableSync =
                appModuleSource(PUSH_SYNC_STORE_PATH).requiredSection(
                    "internal suspend fun durablePushSyncPending(",
                    ".getOrDefault(false)",
                )
            assertTrue(
                "durableNativePushRegistrationSyncPending must read PushTokenStore off-main",
                "withContext(Dispatchers.IO)" in durableSync &&
                    "PushTokenStore.create(context).nativePushRegistrationSyncPending()" in durableSync,
            )
            val applyOutcome = appModuleSource(SUPERVISOR_PATH).functionBody("applyOutcome")
            val clearIndex = applyOutcome.indexOf("capabilityFallbackRequests.clearRuntimeReady()")
            val durableReadIndex = applyOutcome.indexOf("host.durablePushSyncPending()")
            assertTrue(
                "applyOutcome must clear cached fallback readiness before suspending on durablePushSyncPending",
                clearIndex >= 0 && durableReadIndex > clearIndex,
            )
            val attempt =
                appModuleSource(SERVICE_PATH).requiredSection(
                    "private suspend fun superviseRuntimeAttempt(",
                    "private suspend fun drainPendingNativePushRegistrationSync(",
                )
            assertTrue(
                "superviseRuntimeAttempt must preserve deferred push outcomes and gate sync on started runtime",
                ".superviseConnectionRound(" in attempt &&
                    "val runtimeStarted = startNotificationRuntimeForTrigger(appState, trigger)" in attempt &&
                    "if (runtimeStarted) drainPendingNativePushRegistrationSync(appState)" in attempt,
            )
            assertTerminalExhaustionNotifiesFallbackAndReleasesConnection()
        }

    /** Exercises the real coordinator on terminal push-wake failure so mutations cannot bypass the gate. */
    private suspend fun assertTerminalExhaustionNotifiesFallbackAndReleasesConnection() {
        val unavailable = mutableListOf<Long>()
        val releasedStartIds = mutableListOf<Int>()
        val requests = CapabilityFallbackServiceRequests()
        val supervisor = NotificationRuntimeSupervisor(NotificationRuntimeRetryPolicy(maxAttempts = 1)) {}
        val coordinator =
            NotificationBootstrapCoordinator(
                object : NotificationBootstrapHost {
                    override val latestStartId = 4
                    override val pendingPushWakeGeneration = 1L
                    override var completedPushWakeGeneration = 0L
                    override var pendingUserOwnedStart = false
                    override val pendingNativePushRegistrationSync = false
                    override val backgroundConnectionEnabled = false
                    override val capabilityFallbackRequests = requests

                    override suspend fun superviseAttempt(trigger: ForegroundStartTrigger) =
                        supervisor.superviseAttempt(
                            recoveryAllowed = { true },
                            startRuntime = {
                                requests.onRuntimeStarted()
                                requests.register(55L)
                                error("push failed")
                            },
                        )

                    override fun onCapabilityFallbackStarted(generations: Set<Long>) = Unit

                    override fun onCapabilityFallbackUnavailable(generations: Set<Long>) {
                        unavailable += generations
                    }

                    /** These cases do not look at the stalled state. */
                    override fun onConnectionStalled(stalled: Boolean) = Unit

                    /** No further start command arrives in these cases. */
                    override suspend fun awaitNextStart() = awaitCancellation()

                    override fun recordPendingPushWakeCatchUp() = Unit

                    override fun releaseConnection(startId: Int) {
                        releasedStartIds += startId
                    }

                    override fun onDiagnostic(
                        event: NotificationBootstrapDiagnostic,
                        attempts: Int,
                    ) = Unit
                },
            )

        val action =
            coordinator.run(
                initialTrigger = ForegroundStartTrigger.PushWake,
                bootstrapStartId = 4,
                stopWhenFinished = true,
            )

        assertEquals(NotificationRuntimeBootstrapAction.Finish, action)
        assertEquals(listOf(55L), unavailable)
        assertTrue(4 in releasedStartIds)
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
