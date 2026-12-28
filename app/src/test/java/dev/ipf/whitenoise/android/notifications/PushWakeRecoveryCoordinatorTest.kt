package dev.ipf.whitenoise.android.notifications

import android.app.Application
import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.NetworkType
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.PushWakeRecoveryController
import dev.ipf.whitenoise.android.state.PushWakeRecoveryHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Proves dispatch and durable scheduling decisions without requiring a live push server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PushWakeRecoveryCoordinatorTest {
    private lateinit var store: PushTokenStore
    private var serviceStarts = 0
    private val scheduled = mutableListOf<Boolean>()
    private var serviceAccepted = false
    private var ownerAccepted = false
    private var scheduleAccepted = true

    /** Each scenario has independent platform bookkeeping. */
    @Before
    fun setUp() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("wake-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        store = PushTokenStore(prefs)
    }

    /** A rejected high-priority start must leave a confirmed expedited scheduling request. */
    @Test
    fun rejectedServiceSchedulesRecovery() =
        runTest {
            assertEquals(PushWakeDispatch.Scheduled, coordinator().receive(PushWakePriority.High))
            assertEquals(1, serviceStarts)
            assertEquals(listOf(true), scheduled)
            assertTrue(store.pushWakeCatchUpPending())
        }

    /** Only received priority can grant the high-priority route. */
    @Test
    fun downgradedAndUnknownPrioritiesUseRegularWork() =
        runTest {
            coordinator().receive(PushWakePriority.Normal, PushWakePriority.High)
            coordinator().receive(PushWakePriority.Unknown, PushWakePriority.High)
            assertEquals(0, serviceStarts)
            assertEquals(listOf(false, false), scheduled)
        }

    /** Backlog deletion requests native recovery even without any message payload. */
    @Test
    fun deletedBacklogUsesTheSameDurableGeneration() =
        runTest {
            coordinator().receive(PushWakePriority.High, deleted = true)
            assertEquals(0, serviceStarts)
            assertEquals(listOf(false), scheduled)
            assertTrue(store.pushWakeCatchUpPending())
        }

    /** An explicitly accepting runtime prevents redundant platform starts. */
    @Test
    fun existingOwnerAcceptsResponsibility() =
        runTest {
            ownerAccepted = true
            assertEquals(PushWakeDispatch.Owner, coordinator().receive(PushWakePriority.High))
            assertEquals(0, serviceStarts)
            assertTrue(scheduled.isEmpty())
        }

    /** Keep the eligible service path without scheduling a competing worker. */
    @Test
    fun acceptedServiceKeepsHighPriorityRoute() =
        runTest {
            serviceAccepted = true
            assertEquals(PushWakeDispatch.Service, coordinator().receive(PushWakePriority.High))
            assertTrue(scheduled.isEmpty())
        }

    /** Failed enqueue retains the obligation and is never labelled durable success. */
    @Test
    fun enqueueFailureIsExplicit() =
        runTest {
            scheduleAccepted = false
            assertEquals(PushWakeDispatch.ScheduleFailed, coordinator().receive(PushWakePriority.Normal))
            assertTrue(store.pushWakeCatchUpPending())
        }

    /** Platform scheduling excludes API-30 foreground emulation and supports quota downgrade on newer devices. */
    @Test
    fun requestConstraintsAndApi30Fallback() {
        val legacy = pushWakeWorkRequest(true, 30).workSpec
        val modern = pushWakeWorkRequest(true, 34).workSpec
        assertFalse(legacy.expedited)
        assertTrue(modern.expedited)
        assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, modern.outOfQuotaPolicy)
        assertEquals(NetworkType.CONNECTED, modern.constraints.requiredNetworkType)
        assertFalse(modern.constraints.requiresCharging())
        assertFalse(modern.constraints.requiresBatteryNotLow())
        assertEquals(BackoffPolicy.EXPONENTIAL, modern.backoffPolicy)
        assertEquals(30_000L, modern.backoffDelayDuration)
        assertFalse(pushWakeWorkRequest(true, 34, 30_000L).workSpec.expedited)
    }

    /** A finishing RUNNING worker receives one successor; 100 subsequent schedules reuse it. */
    @Test
    fun finishingWorkerAndBurstRetainOnlyOneSuccessor() {
        store.recordPendingPushWakeCatchUp()
        val states = mutableListOf(WorkInfo.State.RUNNING)
        var enqueues = 0
        repeat(100) {
            store.recordPendingPushWakeCatchUp()
            assertTrue(
                PushWakeRecoveryScheduler.schedule(store, { states }) {
                    enqueues++
                    states += WorkInfo.State.BLOCKED
                },
            )
        }
        assertEquals(1, enqueues)
        assertEquals(101L, store.pendingPushWakeCatchUpGeneration())
    }

    /** Neither a terminal prerequisite nor an absent marker leaves work permanently blocked or idle polling. */
    @Test
    fun terminalStatesRecoverAndIdleDoesNotSchedule() {
        var enqueues = 0
        assertTrue(PushWakeRecoveryScheduler.schedule(store, { error("idle must not query") }) { enqueues++ })
        store.recordPendingPushWakeCatchUp()
        for (state in listOf(WorkInfo.State.SUCCEEDED, WorkInfo.State.FAILED, WorkInfo.State.CANCELLED)) {
            assertTrue(PushWakeRecoveryScheduler.schedule(store, { listOf(state) }) { enqueues++ })
        }
        assertEquals(3, enqueues)
        assertFalse(PushWakeRecoveryScheduler.schedule(store, { emptyList() }) { error("disk failure") })
        assertTrue(store.pushWakeCatchUpPending())
    }

    /** Reopening the store after process death preserves budget and newer generations. */
    @Test
    fun retryBudgetSurvivesOwnersBurstsAndRestart() =
        runTest {
            var now = 1_000L
            store.recordPendingPushWakeCatchUp()
            repeat(4) {
                assertTrue(store.claimPushWakeAttempt(now) != null)
                assertTrue(store.deferPushWakeRetry(now))
                // More receives than the attempt cap, so a receive that spent an attempt would exhaust the budget.
                repeat(PUSH_WAKE_MAX_ATTEMPTS + 1) { coordinator(now).receive(PushWakePriority.High) }
                now += 240_000L
            }
            assertEquals(4, store.pushWakeAttempts())
            assertTrue(store.claimPushWakeAttempt(now) == null)
            val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("wake-test", Context.MODE_PRIVATE)
            val restarted = PushTokenStore(prefs)
            assertEquals(4, restarted.pushWakeAttempts())
            assertTrue(restarted.admitPushWakeEpisode(now))
            assertTrue(restarted.claimPushWakeAttempt(now) != null)
            assertEquals(1, restarted.pushWakeAttempts())
        }

    /** A second wake under retry backoff returns Deferred without spending budget or stranding Keep Connected. */
    @Test
    fun overlappingSecondWakeUnderRetryBackoffDefersCleanlyIntoQueuedNonPushRecovery() =
        runTest {
            val now = 1_000L
            store.recordPendingPushWakeCatchUp()
            var pushStarts = 0
            var nonPushStarts = 0
            val ensureRuntime: suspend () -> Boolean = {
                nonPushStarts += 1
                if (nonPushStarts == 1) error("transient non-push failure")
                true
            }
            val controller =
                PushWakeRecoveryController(
                    pushTokenStore = store,
                    pushWakeStorageDispatcher = Dispatchers.Unconfined,
                    pushWakeNowMs = { now },
                    schedulePushWakeRecovery = { true },
                    notificationScope = backgroundScope,
                    catchUpWindow = NotificationCatchUpWindow(clock = { now }),
                    host =
                        testPushWakeRecoveryHost(
                            onPushDrain = {
                                pushStarts += 1
                                error("wake A network failure")
                            },
                            onEnsureRuntime = ensureRuntime,
                        ),
                )
            val host = TwoWakeRecoveryBootstrapHost(store, controller, ensureRuntime)
            val action =
                NotificationBootstrapCoordinator(host).run(
                    initialTrigger = ForegroundStartTrigger.PushWake,
                    bootstrapStartId = 1,
                    stopWhenFinished = true,
                )

            assertEquals(NotificationRuntimeBootstrapAction.Finish, action)
            assertEquals(
                listOf(
                    ForegroundStartTrigger.PushWake,
                    ForegroundStartTrigger.PushWake,
                    ForegroundStartTrigger.UserToggle,
                ),
                host.triggers,
            )
            assertEquals(1, pushStarts)
            assertEquals(2, nonPushStarts)
            assertEquals(1, store.pushWakeAttempts())
            assertTrue(store.pushWakeRetryDelay(now) > 0L)
            assertEquals(listOf(42L), host.fallbackStarted)
            assertTrue(host.fallbackUnavailable.isEmpty())
            assertFalse(host.pendingUserOwnedStart)
            assertTrue(host.releasedStartIds.isEmpty())
        }

    /** A backoff-deferred push wake still drains a durable registration-sync flag when in-memory sync is clear. */
    @Test
    fun deferredPushWakeDuringBackoffDrainsDurableRegistrationSyncWithClearInMemoryFlag() =
        runTest {
            val now = 1_000L
            store.recordPendingPushWakeCatchUp()
            assertTrue(store.claimPushWakeAttempt(now) != null)
            assertTrue(store.deferPushWakeRetry(now))
            store.recordPendingNativePushRegistrationSync()
            var pushStarts = 0
            var nonPushStarts = 0
            var syncCalls = 0
            val controller =
                PushWakeRecoveryController(
                    pushTokenStore = store,
                    pushWakeStorageDispatcher = Dispatchers.Unconfined,
                    pushWakeNowMs = { now },
                    schedulePushWakeRecovery = { true },
                    notificationScope = backgroundScope,
                    catchUpWindow = NotificationCatchUpWindow(clock = { now }),
                    host =
                        testPushWakeRecoveryHost(
                            onPushDrain = {
                                pushStarts += 1
                                true
                            },
                            onEnsureRuntime = {
                                nonPushStarts += 1
                                true
                            },
                        ),
                )
            val host =
                DurableSyncDeferralBootstrapHost(
                    store = store,
                    controller = controller,
                    onEnsureAndSync = {
                        nonPushStarts += 1
                        if (store.nativePushRegistrationSyncPending()) {
                            syncCalls += 1
                            store.clearPendingNativePushRegistrationSync()
                        }
                        true
                    },
                )

            val action =
                NotificationBootstrapCoordinator(host).run(
                    initialTrigger = ForegroundStartTrigger.PushWake,
                    bootstrapStartId = 1,
                    stopWhenFinished = true,
                )

            assertEquals(NotificationRuntimeBootstrapAction.Finish, action)
            assertEquals(
                listOf(ForegroundStartTrigger.PushWake, ForegroundStartTrigger.SystemWake),
                host.triggers,
            )
            assertEquals(0, pushStarts)
            assertEquals(1, nonPushStarts)
            assertEquals(1, syncCalls)
            assertFalse(store.nativePushRegistrationSyncPending())
            assertEquals(listOf(1), host.releasedStartIds)
        }

    /**
     * When the fourth reserved catch-up goes stale while queued on `marmotTransfer`, releasing its claim keeps the
     * four-attempt budget open so the next retry under the new network generation can run and succeed.
     */
    @Test
    fun fourthReservedCatchUpSkippedWhileQueuedReleasesBudgetForRetry() =
        runBlocking {
            var now = 1_000L
            store.recordPendingPushWakeCatchUp()
            repeat(PUSH_WAKE_MAX_ATTEMPTS - 1) {
                assertTrue(store.claimPushWakeAttempt(now) != null)
                assertTrue(store.deferPushWakeRetry(now))
                now += 240_000L
            }
            val networkGeneration = AtomicLong(1L)
            val nativeCatchUpCalls = AtomicInteger(0)
            val occupied = CountDownLatch(1)
            val stall = CountDownLatch(1)
            val catchUpQueued = CountDownLatch(1)
            val transferExecutor = Executors.newSingleThreadExecutor { Thread(it, "wn-push-wake-transfer") }
            val transferDispatcher = countingTransferDispatcher(transferExecutor, occupied, catchUpQueued)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val delegate = testPushWakeRecoveryHost({ true }, { true })
            val host = queuedCatchUpHost(delegate, networkGeneration, transferDispatcher, nativeCatchUpCalls)
            val controller =
                PushWakeRecoveryController(
                    pushTokenStore = store,
                    pushWakeStorageDispatcher = Dispatchers.Unconfined,
                    pushWakeNowMs = { now },
                    schedulePushWakeRecovery = { true },
                    notificationScope = scope,
                    catchUpWindow = NotificationCatchUpWindow(clock = { now }),
                    host = host,
                )
            val blocker =
                launch(Dispatchers.Default) {
                    withContext(transferDispatcher) {
                        occupied.countDown()
                        stall.await(5, TimeUnit.SECONDS)
                    }
                }
            try {
                assertTrue(occupied.await(5, TimeUnit.SECONDS))
                val firstAttempt = async(Dispatchers.Default) { controller.launchCatchUpAccounts().await() }
                assertTrue("fourth attempt must queue on transfer lane", catchUpQueued.await(5, TimeUnit.SECONDS))
                assertEquals(PUSH_WAKE_MAX_ATTEMPTS, store.pushWakeAttempts())
                networkGeneration.set(2L)
                stall.countDown()
                assertFalse(withTimeout(5_000) { firstAttempt.await() }.succeeded)
                assertEquals(0, nativeCatchUpCalls.get())
                assertEquals(PUSH_WAKE_MAX_ATTEMPTS - 1, store.pushWakeAttempts())
                assertEquals(0L, store.pushWakeRetryDelay(now))
                val secondResult = withTimeout(5_000) { controller.launchCatchUpAccounts().await() }
                assertTrue("released reservation must allow retry under new generation", secondResult.succeeded)
                assertEquals(1, nativeCatchUpCalls.get())
                assertEquals(0, store.pushWakeAttempts())
            } finally {
                stall.countDown()
                withTimeout(5_000) { blocker.join() }
                scope.cancel()
                transferExecutor.shutdownNow()
            }
        }

    private class DurableSyncDeferralBootstrapHost(
        private val store: PushTokenStore,
        private val controller: PushWakeRecoveryController,
        private val onEnsureAndSync: suspend () -> Boolean,
    ) : NotificationBootstrapHost {
        private val pushSupervisor = NotificationRuntimeSupervisor(NotificationRuntimeRetryPolicy(maxAttempts = 1)) {}
        private val runtimeSupervisor =
            NotificationRuntimeSupervisor(NotificationRuntimeRetryPolicy(maxAttempts = 4)) {}

        override val latestStartId = 1
        override val pendingPushWakeGeneration = 1L
        override var completedPushWakeGeneration = 0L
        override var pendingUserOwnedStart = false
        override val pendingNativePushRegistrationSync = false
        override val capabilityFallbackRequests = CapabilityFallbackServiceRequests()

        /** Keep connected is never chosen for this host. */
        override suspend fun keepConnectedMayRun() = false

        val triggers = mutableListOf<ForegroundStartTrigger>()
        val releasedStartIds = mutableListOf<Int>()

        override suspend fun durablePushSyncPending() = store.nativePushRegistrationSyncPending()

        override suspend fun superviseAttempt(trigger: ForegroundStartTrigger): NotificationRuntimeSupervisionOutcome {
            triggers += trigger
            val supervisor = if (trigger == ForegroundStartTrigger.PushWake) pushSupervisor else runtimeSupervisor
            return supervisor.superviseAttempt(
                recoveryAllowed = { true },
                startRuntime = {
                    if (trigger == ForegroundStartTrigger.PushWake) {
                        controller.runPushWakeRecoveryAttempt()
                    } else {
                        onEnsureAndSync()
                    }
                },
            )
        }

        override fun onCapabilityFallbackStarted(generations: Set<Long>) = Unit

        override fun onCapabilityFallbackUnavailable(generations: Set<Long>) = Unit

        /** These cases do not look at the stalled state. */
        override fun onConnectionStalled(stalled: Boolean) = Unit

        /** No further start command arrives in these cases. */
        override suspend fun awaitNextStart() = awaitCancellation()

        override fun recordPendingPushWakeCatchUp() = Unit

        override fun releaseConnection(startId: Int) {
            if (startId !in releasedStartIds) releasedStartIds += startId
        }

        override fun onDiagnostic(
            event: NotificationBootstrapDiagnostic,
            attempts: Int,
        ) = Unit
    }

    /** Builds a minimal `PushWakeRecoveryHost` fixture forwarding push-drain and runtime-start callbacks. */
    private fun testPushWakeRecoveryHost(
        onPushDrain: suspend () -> Boolean,
        onEnsureRuntime: suspend () -> Boolean,
    ): PushWakeRecoveryHost =
        object : PushWakeRecoveryHost {
            override val activeAccountRef: String? = null
            override val runtimeGeneration = 1
            override val phase = AppPhase.Ready
            override val appInForeground = false
            override val bootstrapCompleted = true
            override val networkNotificationRecoverySuppressed = false
            override val validatedConnectivityRecoveryGeneration = 1L
            override val networkRecoveryActive = false

            override fun captureNetworkGeneration() = 1L

            override fun isNetworkGenerationCurrent(generation: Long) = true

            override fun recordStartupRelayCatchUpReady() = Unit

            /** Unused transfer hook in coordinator lifecycle tests that never invoke native catch-up. */
            override suspend fun <T> marmotTransfer(
                traceSection: String,
                block: suspend MarmotInterface.() -> T,
            ): T = error("unused")

            override fun notificationRuntimeRecoveryGeneration() = 1L

            override fun notificationRuntimeRecoveryAllowed(generation: Long) = true

            override suspend fun ensureNotificationRuntimeStartedAndAwaitPushDrain() = onPushDrain()

            override suspend fun ensureNotificationRuntimeStarted() = onEnsureRuntime()

            override suspend fun syncNativePushRegistrationIfEnabled() = true
        }

    private class TwoWakeRecoveryBootstrapHost(
        private val store: PushTokenStore,
        private val controller: PushWakeRecoveryController,
        private val ensureRuntime: suspend () -> Boolean,
    ) : NotificationBootstrapHost {
        private val pushSupervisor = NotificationRuntimeSupervisor(NotificationRuntimeRetryPolicy(maxAttempts = 1)) {}
        private val runtimeSupervisor =
            NotificationRuntimeSupervisor(NotificationRuntimeRetryPolicy(maxAttempts = 4)) {}
        private var queuedSecondWake = false

        override var latestStartId = 1
        override var pendingPushWakeGeneration = 1L
        override var completedPushWakeGeneration = 0L
        override var pendingUserOwnedStart = false
        override val pendingNativePushRegistrationSync = false
        var backgroundConnectionEnabled = false
        override val capabilityFallbackRequests = CapabilityFallbackServiceRequests()

        /** Notifications count as allowed here, so [backgroundConnectionEnabled] alone answers. */
        override suspend fun keepConnectedMayRun() = backgroundConnectionEnabled

        val triggers = mutableListOf<ForegroundStartTrigger>()
        val fallbackStarted = mutableListOf<Long>()
        val fallbackUnavailable = mutableListOf<Long>()
        val releasedStartIds = mutableListOf<Int>()

        override suspend fun superviseAttempt(trigger: ForegroundStartTrigger): NotificationRuntimeSupervisionOutcome {
            triggers += trigger
            if (!queuedSecondWake) {
                queuedSecondWake = true
                store.recordPendingPushWakeCatchUp()
                latestStartId = 3
                pendingPushWakeGeneration = 2L
                pendingUserOwnedStart = true
                backgroundConnectionEnabled = true
                capabilityFallbackRequests.register(42L)
            }
            val supervisor = if (trigger == ForegroundStartTrigger.PushWake) pushSupervisor else runtimeSupervisor
            return supervisor.superviseAttempt(
                recoveryAllowed = { true },
                startRuntime = {
                    if (trigger == ForegroundStartTrigger.PushWake) {
                        controller.runPushWakeRecoveryAttempt()
                    } else {
                        ensureRuntime()
                    }
                },
            )
        }

        override fun onCapabilityFallbackStarted(generations: Set<Long>) {
            fallbackStarted += generations
        }

        override fun onCapabilityFallbackUnavailable(generations: Set<Long>) {
            fallbackUnavailable += generations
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
    }

    /** Constructs independent dispatch seams around the same durable episode. */
    private fun coordinator(now: Long = 1_000L) =
        PushWakeRecoveryCoordinator(
            store = store,
            acceptOwner = { ownerAccepted },
            startService = {
                serviceStarts++
                serviceAccepted
            },
            schedule = {
                scheduled += it
                scheduleAccepted
            },
            nowMs = { now },
        )
}
