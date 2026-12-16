package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.Application
import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.NotificationSettingsFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import dev.ipf.whitenoise.android.notifications.NotificationStreamForegroundService
import dev.ipf.whitenoise.android.notifications.PushServerConfig
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.notifications.PushTokenStore
import dev.ipf.whitenoise.android.requiredSection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Enforces that unlock, reconnect, independent drain completion, and foreground FCM reconciliation
 * never acquire [PushTokenStore.LOCK] or read push storage synchronously on Main (#5388).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PushWakeMainThreadOffloadCoverageTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val app: Application
        get() = RuntimeEnvironment.getApplication()

    /** Unlock / lifecycle resume never blocks Main on PushTokenStore.LOCK and drains once released. */
    @Test
    fun resumePushWakeEpisodeFromLifecycleDoesNotAcquirePushTokenStoreLockOnMain() =
        withOffloadHarness(app, "resume-lock") { harness ->
            assertTrue(harness.store.recordPendingPushWakeCatchUp())
            val drained = CompletableDeferred<Unit>()
            harness.onEnsureRuntime = {
                val succeeded = harness.controller.drainPendingPushWakeCatchUpIfNeeded()
                if (succeeded) drained.complete(Unit)
                succeeded
            }

            withPushTokenStoreLockHeld { lockStillHeld ->
                harness.recorder.armed.set(true)
                harness.dispatchOnMain { harness.controller.resumePushWakeEpisodeFromLifecycle() }
                harness.assertMainResponsiveWhileLockHeld(lockStillHeld)
            }
            withTimeout(OFFLOAD_WAIT_MS) { drained.await() }
            harness.recorder.armed.set(false)

            assertFalse(harness.store.pushWakeCatchUpPending())
            assertTrue(harness.scheduleCalls.get() > 0)
            assertEquals(emptyList<String>(), harness.recorder.onMainThread.toList())
        }

    /** Direct drain scheduling never acquires PushTokenStore.LOCK on Main and executes once released. */
    @Test
    fun schedulePendingPushWakeCatchUpDrainDoesNotAcquirePushTokenStoreLockOnMain() =
        withOffloadHarness(app, "schedule-lock") { harness ->
            assertTrue(harness.store.recordPendingPushWakeCatchUp())
            val drained = CompletableDeferred<Unit>()
            harness.onEnsureRuntime = {
                val succeeded = harness.controller.drainPendingPushWakeCatchUpIfNeeded()
                if (succeeded) drained.complete(Unit)
                succeeded
            }

            withPushTokenStoreLockHeld { lockStillHeld ->
                harness.recorder.armed.set(true)
                harness.dispatchOnMain { harness.controller.schedulePendingPushWakeCatchUpDrain() }
                harness.assertMainResponsiveWhileLockHeld(lockStillHeld)
            }
            withTimeout(OFFLOAD_WAIT_MS) { drained.await() }
            harness.recorder.armed.set(false)

            assertFalse(harness.store.pushWakeCatchUpPending())
            assertEquals(1, harness.ensureRuntimeCalls.get())
            assertEquals(emptyList<String>(), harness.recorder.onMainThread.toList())
        }

    /** Drain completion follow-up never acquires PushTokenStore.LOCK on Main and drains a newer wake. */
    @Test
    fun drainCompletionFollowUpDoesNotAcquirePushTokenStoreLockOnMain() =
        withOffloadHarness(app, "completion-lock") { harness ->
            assertTrue(harness.store.recordPendingPushWakeCatchUp())
            val firstDrainCompleted = CompletableDeferred<Unit>()
            val secondDrainCompleted = CompletableDeferred<Unit>()
            val lockHeld = CountDownLatch(1)
            val releaseLock = CountDownLatch(1)
            val lockStillHeld = AtomicBoolean(false)
            val lockReleasedPrematurely = AtomicBoolean(false)
            var lockThread: Thread? = null

            harness.onEnsureRuntime = {
                if (harness.ensureRuntimeCalls.get() == 1) {
                    assertTrue(harness.controller.drainPendingPushWakeCatchUpIfNeeded())
                    lockThread =
                        Thread(
                            {
                                synchronized(PushTokenStore.LOCK) {
                                    harness.store.recordPendingPushWakeCatchUp()
                                    lockStillHeld.set(true)
                                    lockHeld.countDown()
                                    if (!releaseLock.await(15_000L, TimeUnit.MILLISECONDS)) {
                                        lockReleasedPrematurely.set(true)
                                    }
                                    lockStillHeld.set(false)
                                }
                            },
                            "push-lock-holder-completion",
                        ).apply { start() }
                    assertTrue(lockHeld.await(OFFLOAD_WAIT_MS, TimeUnit.MILLISECONDS))
                    firstDrainCompleted.complete(Unit)
                    true
                } else {
                    val succeeded = harness.controller.drainPendingPushWakeCatchUpIfNeeded()
                    if (succeeded) secondDrainCompleted.complete(Unit)
                    succeeded
                }
            }

            try {
                harness.recorder.armed.set(true)
                harness.dispatchOnMain { harness.controller.schedulePendingPushWakeCatchUpDrain() }
                withTimeout(OFFLOAD_WAIT_MS) { firstDrainCompleted.await() }
                harness.assertMainResponsiveWhileLockHeld { lockStillHeld.get() }
                assertEquals(1, harness.ensureRuntimeCalls.get())
                releaseLock.countDown()
                withTimeout(OFFLOAD_WAIT_MS) { secondDrainCompleted.await() }
                harness.recorder.armed.set(false)

                assertEquals(2, harness.ensureRuntimeCalls.get())
                assertFalse(harness.store.pushWakeCatchUpPending())
                assertEquals(emptyList<String>(), harness.recorder.onMainThread.toList())
            } finally {
                releaseLock.countDown()
                lockThread?.join(OFFLOAD_WAIT_MS)
            }
            assertFalse(lockReleasedPrematurely.get())
        }

    /** Reconnect recovery reads wake generation off-main before catch-up and preserves circuit exhaustion rules. */
    @Test
    fun noteNetworkRecoveryAttemptDoesNotAcquirePushTokenStoreLockOnMainAndPreservesCircuitOrdering() =
        withOffloadHarness(app, "reconnect-lock") { harness ->
            assertTrue(harness.store.recordPendingPushWakeCatchUp())
            val catchUpAttempts = AtomicInteger()
            val independentDrains = AtomicInteger()
            val secondDrainDone = CompletableDeferred<Unit>()
            val firstEdgeSettled = CompletableDeferred<Unit>()
            val currentEdge = AtomicLong(7L)
            harness.host.validatedConnectivityRecoveryGeneration = 7L

            harness.onEnsureRuntime = {
                independentDrains.incrementAndGet()
                val ok = harness.controller.drainPendingPushWakeCatchUpIfNeeded()
                if (ok) secondDrainDone.complete(Unit)
                ok
            }
            val coordinator = buildReconnectCoordinator(harness, catchUpAttempts, currentEdge, firstEdgeSettled)
            harness.host.isNetworkRecoveryActive = { coordinator.isActive() }

            withPushTokenStoreLockHeld { lockStillHeld ->
                harness.recorder.armed.set(true)
                harness.dispatchOnMain { coordinator.noteNetworkRestored(7L) }
                harness.assertMainResponsiveWhileLockHeld(lockStillHeld)
                assertEquals(0, catchUpAttempts.get())
            }

            withTimeout(OFFLOAD_WAIT_MS) { firstEdgeSettled.await() }
            harness.awaitStorageIdle()
            harness.awaitMainIdle()
            assertEquals(4, catchUpAttempts.get())
            assertEquals(0, independentDrains.get())

            currentEdge.set(8L)
            harness.host.validatedConnectivityRecoveryGeneration = 8L
            harness.runOnMain { coordinator.noteNetworkRestored(8L) }
            withTimeout(OFFLOAD_WAIT_MS) { secondDrainDone.await() }
            harness.recorder.armed.set(false)

            assertEquals(8, catchUpAttempts.get())
            assertEquals(1, independentDrains.get())
            assertFalse(harness.store.pushWakeCatchUpPending())
            assertEquals(emptyList<String>(), harness.recorder.onMainThread.toList())
        }

    /** Cross-thread connectivity scheduling racing with an active worker never self-invalidates or drops a drain. */
    @Test
    fun crossThreadScheduleRaceNeverSelfInvalidatesActiveWorker() =
        withOffloadHarness(app, "cross-thread-race") { harness ->
            repeat(40) { iteration ->
                assertTrue(harness.store.recordPendingPushWakeCatchUp())
                val drained = CompletableDeferred<Unit>()
                harness.onEnsureRuntime = {
                    val ok = harness.controller.drainPendingPushWakeCatchUpIfNeeded()
                    if (ok) drained.complete(Unit)
                    ok
                }
                val startBurst = CountDownLatch(1)
                val producerDone = CountDownLatch(1)
                val connectivityThread =
                    Thread(
                        {
                            startBurst.await(OFFLOAD_WAIT_MS, TimeUnit.MILLISECONDS)
                            repeat(8) { harness.controller.schedulePendingPushWakeCatchUpDrain() }
                            producerDone.countDown()
                        },
                        "connectivity-callback-$iteration",
                    ).apply { start() }
                try {
                    harness.dispatchOnMain { harness.controller.schedulePendingPushWakeCatchUpDrain() }
                    startBurst.countDown()
                    assertTrue(producerDone.await(OFFLOAD_WAIT_MS, TimeUnit.MILLISECONDS))
                    withTimeout(OFFLOAD_WAIT_MS) { drained.await() }
                    harness.awaitSettled()
                    assertFalse(
                        "iteration $iteration must drain without self-invalidation",
                        harness.store.pushWakeCatchUpPending(),
                    )
                } finally {
                    startBurst.countDown()
                    connectivityThread.join(OFFLOAD_WAIT_MS)
                }
            }
        }

    /** Stale gen 1 read is discarded after gen 1 ack, while a fresh gen 2 read is preserved and drained. */
    @Test
    fun concurrentAcknowledgementRejectsStaleGenerationOneAndPreservesGenerationTwo() =
        runBlocking {
            assertStaleGenerationOneRejectedAfterAck(app)
            assertFreshGenerationTwoPreservedAfterGenerationOneAck(app)
        }

    /** Suppression or a newer edge during suspended onRecoveryAttemptStarted defers without charging or exhausting. */
    @Test
    fun suppressionOrNewerEdgeDuringSuspendedRecoveryAttemptStartDefersCleanly() =
        withOffloadHarness(app, "reconnect-suppression") { harness ->
            assertSuppressionDuringAttemptFourPreservesEdge(harness)
            assertNewerEdgeDuringAttemptStartSupersedesOldEdge(harness)
        }

    /** A non-cancellation drain failure still schedules follow-up for a newer wake and skips an unchanged trigger. */
    @Test
    fun exceptionalDrainFailureStillDrainsNewerPushWakeGenerationAndSkipsUnchangedTrigger() =
        withOffloadHarness(app, "exceptional-drain") { harness ->
            assertTrue(harness.store.recordPendingPushWakeCatchUp())
            val genTwoDrained = CompletableDeferred<Unit>()
            harness.onEnsureRuntime = {
                if (harness.ensureRuntimeCalls.get() == 1) {
                    withContext(Dispatchers.IO) { harness.store.recordPendingPushWakeCatchUp() }
                    error("synthetic receiver startup timeout")
                } else {
                    val ok = harness.controller.drainPendingPushWakeCatchUpIfNeeded()
                    if (ok) genTwoDrained.complete(Unit)
                    ok
                }
            }

            harness.runOnMain { harness.controller.schedulePendingPushWakeCatchUpDrain() }
            withTimeout(OFFLOAD_WAIT_MS) { genTwoDrained.await() }
            harness.awaitSettled()
            assertEquals(2, harness.ensureRuntimeCalls.get())
            assertFalse(harness.store.pushWakeCatchUpPending())

            // Without a newer wake, a failing drain must not loop/retry the unchanged trigger.
            assertTrue(harness.store.recordPendingPushWakeCatchUp())
            val thirdAttemptFailed = CompletableDeferred<Unit>()
            harness.onEnsureRuntime = {
                thirdAttemptFailed.complete(Unit)
                error("unchanged trigger failure")
            }
            harness.runOnMain { harness.controller.schedulePendingPushWakeCatchUpDrain() }
            withTimeout(OFFLOAD_WAIT_MS) { thirdAttemptFailed.await() }
            harness.awaitSettled()
            assertEquals(3, harness.ensureRuntimeCalls.get())
            assertTrue(harness.store.pushWakeCatchUpPending())
        }

    /** Unavailable Keystore storage defers unlock, reconnect, and schedule checks without crashing or losing wakes. */
    @Test
    fun storageUnavailableDefersUnlockReconnectAndDrainScheduleWithoutCrash() =
        runBlocking {
            val unavailable = AtomicBoolean(false)
            val store = PushTokenStore(unavailableKeyPushPreferences(app, "offload-unavailable-key", unavailable))
            assertTrue(store.recordPendingPushWakeCatchUp())
            val originalGeneration = store.pendingPushWakeCatchUpGeneration()

            withOffloadHarness(app, "storage-unavailable", overrideStore = store) { harness ->
                ShadowLog.clear()
                unavailable.set(true)
                harness.runOnMain {
                    harness.controller.resumePushWakeEpisodeFromLifecycle()
                    harness.controller.schedulePendingPushWakeCatchUpDrain()
                }
                val noteDone = CompletableDeferred<Unit>()
                harness.mainScope.launch {
                    harness.controller.noteNetworkRecoveryAttempt(networkGeneration = 3L)
                    noteDone.complete(Unit)
                }
                withTimeout(OFFLOAD_WAIT_MS) { noteDone.await() }
                harness.awaitStorageIdle()

                assertEquals(0, harness.ensureRuntimeCalls.get())
                assertTrue(ShadowLog.getLogsForTag("PushTokenStorage").any { it.msg == "lifecycle_work_deferred" })

                unavailable.set(false)
                assertEquals(originalGeneration, store.pendingPushWakeCatchUpGeneration())
                val recovered = CompletableDeferred<Unit>()
                harness.onEnsureRuntime = {
                    val ok = harness.controller.drainPendingPushWakeCatchUpIfNeeded()
                    if (ok) recovered.complete(Unit)
                    ok
                }
                harness.runOnMain { harness.controller.schedulePendingPushWakeCatchUpDrain() }
                withTimeout(OFFLOAD_WAIT_MS) { recovered.await() }
                assertFalse(store.pushWakeCatchUpPending())
            }
        }

    /** Teardown, account switch, and runtime replacement drop stale off-main schedule, resume, and reconnect reads. */
    @Test
    fun teardownAccountSwitchAndRuntimeReplacementDropStaleOffMainReads() =
        withOffloadHarness(app, "stale-owner-drops") { harness ->
            assertTrue(harness.store.recordPendingPushWakeCatchUp())

            val cancelDone = CompletableDeferred<Unit>()
            withPushTokenStoreLockHeld { lockStillHeld ->
                harness.dispatchOnMain { harness.controller.schedulePendingPushWakeCatchUpDrain() }
                harness.assertMainResponsiveWhileLockHeld(lockStillHeld)
                val cancelEntered = CountDownLatch(1)
                harness.mainScope.launch {
                    cancelEntered.countDown()
                    harness.controller.cancelDrainAndJoin()
                    cancelDone.complete(Unit)
                }
                assertTrue(cancelEntered.await(OFFLOAD_WAIT_MS, TimeUnit.MILLISECONDS))
                harness.assertMainResponsiveWhileLockHeld(lockStillHeld)
            }
            withTimeout(OFFLOAD_WAIT_MS) { cancelDone.await() }
            harness.awaitStorageIdle()
            harness.awaitMainIdle()
            assertEquals(0, harness.scheduleCalls.get())
            assertEquals(0, harness.ensureRuntimeCalls.get())

            withPushTokenStoreLockHeld { lockStillHeld ->
                harness.dispatchOnMain { harness.controller.schedulePendingPushWakeCatchUpDrain() }
                harness.assertMainResponsiveWhileLockHeld(lockStillHeld)
                harness.runOnMain { harness.host.activeAccountRef = "account-b" }
            }
            harness.awaitStorageIdle()
            harness.awaitMainIdle()
            assertEquals(0, harness.scheduleCalls.get())
            assertEquals(0, harness.ensureRuntimeCalls.get())

            withPushTokenStoreLockHeld { lockStillHeld ->
                harness.dispatchOnMain { harness.controller.resumePushWakeEpisodeFromLifecycle() }
                harness.assertMainResponsiveWhileLockHeld(lockStillHeld)
                harness.runOnMain { harness.host.runtimeGeneration += 1 }
            }
            harness.awaitStorageIdle()
            harness.awaitMainIdle()
            assertEquals(0, harness.scheduleCalls.get())
            assertEquals(0, harness.ensureRuntimeCalls.get())

            val noteDone = CompletableDeferred<Unit>()
            withPushTokenStoreLockHeld { lockStillHeld ->
                harness.mainScope.launch {
                    harness.controller.noteNetworkRecoveryAttempt(networkGeneration = 15L)
                    noteDone.complete(Unit)
                }
                harness.assertMainResponsiveWhileLockHeld(lockStillHeld)
                harness.runOnMain { harness.host.runtimeGeneration += 1 }
            }
            withTimeout(OFFLOAD_WAIT_MS) { noteDone.await() }
            harness.runOnMain { harness.controller.noteNetworkRecoveryExhausted(networkGeneration = 15L) }
            harness.host.validatedConnectivityRecoveryGeneration = 15L
            val drainedAfterStaleDrop = CompletableDeferred<Unit>()
            harness.onEnsureRuntime = {
                val ok = harness.controller.drainPendingPushWakeCatchUpIfNeeded()
                if (ok) drainedAfterStaleDrop.complete(Unit)
                ok
            }
            harness.runOnMain { harness.controller.schedulePendingPushWakeCatchUpDrain() }
            withTimeout(OFFLOAD_WAIT_MS) { drainedAfterStaleDrop.await() }
            assertEquals(1, harness.ensureRuntimeCalls.get())
        }

    /** Foreground FCM selection and rollback read pendingNativePushOff/pendingClears off Main. */
    @Test
    fun foregroundFcmReconciliationAndRollbackDoNotAcquirePushTokenStoreLockOnMain() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(app, false)
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val failUpsert = AtomicBoolean(true)
            val recorder = MainThreadPreferenceAccessRecorder(Thread.currentThread())
            val rawPrefs = app.getSharedPreferences("offload-fcm-reconcile", Context.MODE_PRIVATE)
            rawPrefs.edit().clear().commit()
            val store = PushTokenStore(recorder.wrap(rawPrefs))
            store.setToken("test-token")
            val fixture =
                NotificationBootstrapTestFixture(
                    context = app,
                    accounts = listOf(AccountSummaryFfi("account-a", "account-a-id", true, false, false, true, false)),
                    initialNotificationSettings = NotificationSettingsFfi("account-a", "account-a-id", true, true),
                    nativePushFallbackPlatform = RecordingNativePushFallbackPlatform(app),
                    onUpsertPushRegistration = {
                        if (failUpsert.get()) throw IOException("forced rollback")
                    },
                    pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
                    fcmTokenReader = { "test-token" },
                    nativePushCapabilityResolver = { NativePushCapability.Available },
                )
            try {
                fixture.bootstrap()
                fixture.replacePushTokenStore(store)
                recorder.armed.set(true)
                assertFalse(
                    fixture.runOnMainLooperPumping {
                        fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm)
                    },
                )
                failUpsert.set(false)
                assertTrue(
                    fixture.runOnMainLooperPumping {
                        fixture.appState.setNotificationDeliveryMode(NotificationDeliveryMode.Fcm)
                    },
                )
                recorder.armed.set(false)
                assertTrue(recorder.totalAccesses.get() > 0)
                assertEquals(emptyList<String>(), recorder.onMainThread.toList())
            } finally {
                NotificationStreamForegroundService.stop(app)
                rawPrefs.edit().clear().commit()
                fixture.close()
            }
        }

    /** Structural gate keeps push-wake generation and foreground delivery-mode storage reads off Main. */
    @Test
    fun structuralGateKeepsPushWakeAndDeliveryModeReadsOffMain() {
        val controller = appModuleSource("$STATE_DIR/PushWakeRecoveryController.kt")
        val scheduler = appModuleSource("$STATE_DIR/PushWakeDrainScheduler.kt")
        val networkRecovery = appModuleSource("$STATE_DIR/NotificationNetworkRecovery.kt")
        val modeSelection = appModuleSource("$STATE_DIR/NotificationDeliveryControllerModeSelection.kt")
        val modeRollback = appModuleSource("$STATE_DIR/NotificationDeliveryControllerModeRollback.kt")

        val readOffMain =
            controller.requiredSection(
                "private suspend fun readPendingPushWakeGenerationOffMain()",
                "internal suspend fun catchUpAfterNetworkReconnect()",
            )
        assertTrue(
            "readPendingPushWakeGenerationOffMain must switch to pushWakeStorageDispatcher",
            "withContext(pushWakeStorageDispatcher)" in readOffMain &&
                "observePushState { pushTokenStore.pendingPushWakeCatchUpGeneration() }" in readOffMain,
        )
        assertEquals(
            "pendingPushWakeCatchUpGeneration() must appear only in readPendingPushWakeGenerationOffMain()",
            1,
            Regex("""pendingPushWakeCatchUpGeneration\s*\(""").findAll(controller).count(),
        )
        assertEquals(
            "PushWakeDrainScheduler must never invoke pendingPushWakeCatchUpGeneration() directly",
            0,
            Regex("""pendingPushWakeCatchUpGeneration\s*\(""").findAll(scheduler).count(),
        )
        assertTrue(
            "noteNetworkRecoveryAttempt must be suspend and read generation off-main",
            "suspend fun noteNetworkRecoveryAttempt" in controller &&
                "readPendingPushWakeGenerationOffMain()" in controller.functionBody("noteNetworkRecoveryAttempt"),
        )
        val evaluateDrain = scheduler.functionBody("evaluateDrain")
        assertTrue(
            "drainJob completion must enqueue off-main follow-up without reading storage inline",
            "enqueueAfterDrainFollowUp(" in evaluateDrain && "observePushState" !in evaluateDrain,
        )
        assertTrue(
            "NotificationNetworkRecoveryCoordinator.onRecoveryAttemptStarted must be suspend and revalidated",
            "private val onRecoveryAttemptStarted: suspend (generation: Long) -> Unit" in networkRecovery &&
                "NotificationNetworkRecoveryOutcome.Deferred" in networkRecovery.functionBody("runAttempt"),
        )
        assertTrue(
            "configureNativeDeliveryForAccount must read pendingNativePushOff/pendingClears on storage dispatcher",
            "withContext(pushWakeStorageDispatcher)" in modeSelection.functionBody("configureNativeDeliveryForAccount"),
        )
        assertTrue(
            "rollbackNativePushMode must read pendingNativePushOff on storage dispatcher",
            "withContext(pushWakeStorageDispatcher)" in modeRollback.functionBody("rollbackNativePushMode"),
        )
    }

    private companion object {
        const val STATE_DIR = "src/main/java/dev/ipf/whitenoise/android/state"
    }
}
