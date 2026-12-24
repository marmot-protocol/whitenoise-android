package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NotificationSettingsFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.notifications.BackgroundConnectionPreferences
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import dev.ipf.whitenoise.android.notifications.NotificationCatchUpWindow
import dev.ipf.whitenoise.android.notifications.NotificationStreamForegroundService
import dev.ipf.whitenoise.android.notifications.PushServerConfig
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.notifications.PushTokenPreferences
import dev.ipf.whitenoise.android.notifications.PushTokenStore
import dev.ipf.whitenoise.android.requiredSection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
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
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.security.GeneralSecurityException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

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

    /** Unlock resume and direct drain scheduling never block Main on PushTokenStore.LOCK. */
    @Test
    fun unlockAndDrainSchedulingNeverAcquirePushTokenStoreLockOnMain() =
        withHarness("unlock-schedule") { h ->
            assertTrue(h.store.recordPendingPushWakeCatchUp())
            val resumedDrained = CompletableDeferred<Unit>()
            h.onEnsureRuntime = {
                h.controller.drainPendingPushWakeCatchUpIfNeeded().also { if (it) resumedDrained.complete(Unit) }
            }
            withPushTokenStoreLockHeld { held ->
                h.recorder.armed.set(true)
                h.dispatchOnMain { h.controller.resumePushWakeEpisodeFromLifecycle() }
                h.assertMainResponsive(held)
            }
            withTimeout(WAIT_MS) { resumedDrained.await() }
            h.awaitSettled()
            assertFalse(h.store.pushWakeCatchUpPending())

            assertTrue(h.store.recordPendingPushWakeCatchUp())
            val scheduledDrained = CompletableDeferred<Unit>()
            h.onEnsureRuntime = {
                h.controller.drainPendingPushWakeCatchUpIfNeeded().also { if (it) scheduledDrained.complete(Unit) }
            }
            withPushTokenStoreLockHeld { held ->
                h.dispatchOnMain { h.controller.schedulePendingPushWakeCatchUpDrain() }
                h.assertMainResponsive(held)
            }
            withTimeout(WAIT_MS) { scheduledDrained.await() }
            h.recorder.armed.set(false)
            assertFalse(h.store.pushWakeCatchUpPending())
            assertEquals(emptyList<String>(), h.recorder.onMainThread.toList())
        }

    /** Drain completion follow-up reads off-main when LOCK is held and drains a newer wake on release. */
    @Test
    fun drainCompletionFollowUpNeverAcquiresPushTokenStoreLockOnMain() =
        withHarness("completion-lock") { h ->
            assertTrue(h.store.recordPendingPushWakeCatchUp())
            val firstDone = CompletableDeferred<Unit>()
            val secondDone = CompletableDeferred<Unit>()
            val lockHeld = CountDownLatch(1)
            val releaseLock = CountDownLatch(1)
            val lockStillHeld = AtomicBoolean(false)
            var holder: Thread? = null
            h.onEnsureRuntime = {
                if (h.ensureRuntimeCalls.get() == 1) {
                    assertTrue(h.controller.drainPendingPushWakeCatchUpIfNeeded())
                    holder =
                        Thread {
                            synchronized(PushTokenStore.LOCK) {
                                h.store.recordPendingPushWakeCatchUp()
                                lockStillHeld.set(true)
                                lockHeld.countDown()
                                releaseLock.await(LOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                                lockStillHeld.set(false)
                            }
                        }.apply { start() }
                    assertTrue(lockHeld.await(WAIT_MS, TimeUnit.MILLISECONDS))
                    firstDone.complete(Unit)
                    true
                } else {
                    h.controller.drainPendingPushWakeCatchUpIfNeeded().also { if (it) secondDone.complete(Unit) }
                }
            }
            try {
                h.recorder.armed.set(true)
                h.dispatchOnMain { h.controller.schedulePendingPushWakeCatchUpDrain() }
                withTimeout(WAIT_MS) { firstDone.await() }
                h.assertMainResponsive { lockStillHeld.get() }
                assertEquals(1, h.ensureRuntimeCalls.get())
                releaseLock.countDown()
                withTimeout(WAIT_MS) { secondDone.await() }
                h.recorder.armed.set(false)
                assertEquals(2, h.ensureRuntimeCalls.get())
                assertFalse(h.store.pushWakeCatchUpPending())
                assertEquals(emptyList<String>(), h.recorder.onMainThread.toList())
            } finally {
                releaseLock.countDown()
                holder?.join(WAIT_MS)
            }
        }

    /** Reconnect recovery offloads PushTokenStore.LOCK, preserves circuit ordering, and revalidates suppression. */
    @Test
    fun reconnectAttemptOffloadsLockPreservesCircuitAndRevalidatesSuppression() =
        withHarness("reconnect-lock") { h ->
            assertTrue(h.store.recordPendingPushWakeCatchUp())
            val attempts = AtomicInteger()
            val independentDrains = AtomicInteger()
            val firstSettled = CompletableDeferred<Unit>()
            val secondDrained = CompletableDeferred<Unit>()
            val edge = AtomicLong(7L)
            h.host.validatedConnectivityRecoveryGeneration = 7L
            h.onEnsureRuntime = {
                independentDrains.incrementAndGet()
                h.controller.drainPendingPushWakeCatchUpIfNeeded().also { if (it) secondDrained.complete(Unit) }
            }
            val coordinator =
                NotificationNetworkRecoveryCoordinator(
                    scope = h.mainScope,
                    shouldContinue = { !h.host.networkNotificationRecoverySuppressed },
                    wakeDurableOutbound = { true },
                    ensureNotificationReceiverActive = { true },
                    catchUpAccounts = {
                        if (edge.get() == 8L && attempts.incrementAndGet() == 8) {
                            withContext(Dispatchers.IO) { h.store.recordPendingPushWakeCatchUp() }
                        } else if (edge.get() != 8L) {
                            attempts.incrementAndGet()
                        }
                        AccountCatchUpResult(AccountCatchUpOutcome.Failed)
                    },
                    awaitRetry = { _, _ -> },
                    onDrainCompleted = {
                        h.controller.schedulePendingPushWakeCatchUpDrain()
                        if (edge.get() == 7L) firstSettled.complete(Unit)
                    },
                    onRecoveryAttemptStarted = { h.controller.noteNetworkRecoveryAttempt(it) },
                    onRecoveryExhausted = { gen, _ -> h.controller.noteNetworkRecoveryExhausted(gen) },
                    diagnostics = testRecoveryDiagnostics(nowMillis = { 0L }),
                )
            h.host.isNetworkRecoveryActive = { coordinator.isActive() }

            withPushTokenStoreLockHeld { held ->
                h.recorder.armed.set(true)
                h.dispatchOnMain { coordinator.noteNetworkRestored(7L) }
                h.assertMainResponsive(held)
                assertEquals(0, attempts.get())
            }
            withTimeout(WAIT_MS) { firstSettled.await() }
            h.awaitSettled()
            assertEquals(4, attempts.get())
            assertEquals(0, independentDrains.get())

            edge.set(8L)
            h.host.validatedConnectivityRecoveryGeneration = 8L
            h.dispatchOnMain { coordinator.noteNetworkRestored(8L) }
            withTimeout(WAIT_MS) { secondDrained.await() }
            h.recorder.armed.set(false)
            assertEquals(8, attempts.get())
            assertEquals(1, independentDrains.get())
            assertFalse(h.store.pushWakeCatchUpPending())
            assertEquals(emptyList<String>(), h.recorder.onMainThread.toList())
        }

    /** Suppression during suspended onRecoveryAttemptStarted preserves the edge without exhausting it. */
    @Test
    fun suppressionDuringSuspendedAttemptStartDefersWithoutExhausting() =
        withHarness("reconnect-suppression") { h ->
            val suppressed = AtomicBoolean(false)
            val attemptFourPaused = CompletableDeferred<Unit>()
            val releaseAttemptFour = CompletableDeferred<Unit>()
            val catchUps = AtomicInteger()
            val exhausted = AtomicInteger()
            val hooks = AtomicInteger()
            val recovered = CompletableDeferred<Unit>()
            val coordinator =
                NotificationNetworkRecoveryCoordinator(
                    scope = h.mainScope,
                    shouldContinue = { !suppressed.get() },
                    wakeDurableOutbound = { true },
                    ensureNotificationReceiverActive = { true },
                    catchUpAccounts = {
                        if (catchUps.incrementAndGet() <= 3) {
                            AccountCatchUpResult(AccountCatchUpOutcome.Failed)
                        } else {
                            recovered.complete(Unit)
                            AccountCatchUpResult(AccountCatchUpOutcome.Succeeded)
                        }
                    },
                    awaitRetry = { _, _ -> },
                    onDrainCompleted = {},
                    onRecoveryAttemptStarted = {
                        if (hooks.incrementAndGet() == 4) {
                            attemptFourPaused.complete(Unit)
                            releaseAttemptFour.await()
                        }
                    },
                    onRecoveryExhausted = { _, _ -> exhausted.incrementAndGet() },
                    diagnostics = testRecoveryDiagnostics(nowMillis = { 0L }),
                )
            h.dispatchOnMain { coordinator.noteNetworkRestored(7L) }
            withTimeout(WAIT_MS) { attemptFourPaused.await() }
            suppressed.set(true)
            releaseAttemptFour.complete(Unit)
            h.awaitSettled()
            assertEquals(3, catchUps.get())
            assertEquals(0, exhausted.get())

            suppressed.set(false)
            h.dispatchOnMain { coordinator.resumeIfPending() }
            withTimeout(WAIT_MS) { recovered.await() }
            assertEquals(0, exhausted.get())
        }

    /** A non-cancellation drain failure still drains a newer wake generation recorded mid-drain. */
    @Test
    fun exceptionalDrainFailureStillDrainsNewerPushWakeGeneration() =
        withHarness("exceptional-drain") { h ->
            assertTrue(h.store.recordPendingPushWakeCatchUp())
            val genTwoDrained = CompletableDeferred<Unit>()
            h.onEnsureRuntime = {
                if (h.ensureRuntimeCalls.get() == 1) {
                    withContext(Dispatchers.IO) { h.store.recordPendingPushWakeCatchUp() }
                    error("synthetic receiver startup failure")
                } else {
                    h.controller.drainPendingPushWakeCatchUpIfNeeded().also { if (it) genTwoDrained.complete(Unit) }
                }
            }
            h.dispatchOnMain { h.controller.schedulePendingPushWakeCatchUpDrain() }
            withTimeout(WAIT_MS) { genTwoDrained.await() }
            h.awaitSettled()
            assertEquals(2, h.ensureRuntimeCalls.get())
            assertFalse(h.store.pushWakeCatchUpPending())
        }

    /** Account switch, runtime replacement, recovery teardown, and unavailable storage drop stale reads cleanly. */
    @Test
    fun staleOwnerChangesAndStorageUnavailableDropReadsWithoutCrash() =
        withHarness("stale-owners") { h ->
            assertTrue(h.store.recordPendingPushWakeCatchUp())

            // Account switch while schedule read is blocked on LOCK drops stale result.
            withPushTokenStoreLockHeld { held ->
                h.dispatchOnMain { h.controller.schedulePendingPushWakeCatchUpDrain() }
                h.assertMainResponsive(held)
                h.changeOwnerOnMain { h.host.activeAccountRef = "account-b" }
            }
            h.awaitSettled()
            assertEquals(0, h.scheduleCalls.get())
            assertEquals(0, h.ensureRuntimeCalls.get())

            // Runtime replacement while resumePushWakeEpisodeFromLifecycle() is blocked drops stale resume.
            withPushTokenStoreLockHeld { held ->
                h.dispatchOnMain { h.controller.resumePushWakeEpisodeFromLifecycle() }
                h.assertMainResponsive(held)
                h.changeOwnerOnMain { h.host.runtimeGeneration += 1 }
            }
            h.awaitSettled()
            assertEquals(0, h.scheduleCalls.get())
            assertEquals(0, h.ensureRuntimeCalls.get())

            // Recovery generation advance (teardown/wipe) while schedule read is blocked drops stale result.
            withPushTokenStoreLockHeld { held ->
                h.dispatchOnMain { h.controller.schedulePendingPushWakeCatchUpDrain() }
                h.assertMainResponsive(held)
                h.changeOwnerOnMain { h.host.recoveryGeneration += 1 }
            }
            h.awaitSettled()
            assertEquals(0, h.scheduleCalls.get())
            assertEquals(0, h.ensureRuntimeCalls.get())

            // Unavailable Keystore defers cleanly without crashing or losing the pending wake.
            assertUnavailableStorageDefersCleanly()
        }

    /** Foreground FCM selection and rollback read pendingNativePushOff/pendingClears off Main. */
    @Test
    fun foregroundFcmReconciliationAndRollbackDoNotAcquirePushTokenStoreLockOnMain() =
        runBlocking {
            BackgroundConnectionPreferences.setEnabledDurably(app, false)
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val failUpsert = AtomicBoolean(true)
            val recorder = MainThreadAccessRecorder(Thread.currentThread())
            val rawPrefs = app.getSharedPreferences("offload-fcm-reconcile", Context.MODE_PRIVATE)
            rawPrefs.edit().clear().commit()
            val store = PushTokenStore(recorder.wrap(rawPrefs)).apply { setToken("test-token") }
            val fixture =
                NotificationBootstrapTestFixture(
                    context = app,
                    accounts = listOf(AccountSummaryFfi("account-a", "account-a-id", true, false, false, true, false)),
                    initialNotificationSettings = NotificationSettingsFfi("account-a", "account-a-id", true, true),
                    nativePushFallbackPlatform = RecordingNativePushFallbackPlatform(app),
                    onUpsertPushRegistration = { if (failUpsert.get()) throw IOException("forced rollback") },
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
        assertTrue(
            "noteNetworkRecoveryAttempt must be suspend and read generation off-main",
            "suspend fun noteNetworkRecoveryAttempt" in controller &&
                "readPendingPushWakeGenerationOffMain()" in controller.functionBody("noteNetworkRecoveryAttempt"),
        )
        val schedule = controller.functionBody("schedulePendingPushWakeCatchUpDrain")
        val recheck = controller.functionBody("recheckDrainAfterCompletion")
        assertTrue(
            "schedulePendingPushWakeCatchUpDrain and completion check must use off-main read with owner guard",
            "readPendingPushWakeGenerationOffMain()" in schedule &&
                "captureLifecycleOwner()" in schedule &&
                "ownerIsCurrent()" in schedule &&
                "readPendingPushWakeGenerationOffMain()" in recheck &&
                "ownerIsCurrent()" in recheck,
        )
        assertTrue(
            "NotificationNetworkRecoveryCoordinator.onRecoveryAttemptStarted must be suspend and revalidated",
            "private val onRecoveryAttemptStarted: suspend (generation: Long) -> Unit" in networkRecovery &&
                "NotificationNetworkRecoveryOutcome.Deferred" in networkRecovery.functionBody("runAttempt"),
        )
        assertTrue(
            "configureNativeDeliveryForAccount must read pushTokenStore on pushWakeStorageDispatcher",
            "withContext(pushWakeStorageDispatcher)" in modeSelection.functionBody("configureNativeDeliveryForAccount"),
        )
        assertTrue(
            "rollbackNativePushMode must read pushTokenStore on pushWakeStorageDispatcher",
            "withContext(pushWakeStorageDispatcher)" in modeRollback.functionBody("rollbackNativePushMode"),
        )
    }

    /** Verifies PushTokenStorageException defers unlock, schedule, and reconnect reads without losing wakes. */
    private suspend fun assertUnavailableStorageDefersCleanly() {
        val unavailable = AtomicBoolean(false)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val prefs =
            PushTokenPreferences(
                KeystoreSecureStore(
                    app,
                    "offload-unavailable-key",
                    object : SecureStoreKeyProvider {
                        /** Throws when [unavailable] is set, otherwise returns the test AES key. */
                        override fun secretKey(): SecretKey {
                            if (unavailable.get()) throw GeneralSecurityException("unavailable")
                            return key
                        }
                    },
                ),
                PushTokenStore.LOCK,
            )
        val store = PushTokenStore(prefs)
        assertTrue(store.recordPendingPushWakeCatchUp())
        val originalGen = store.pendingPushWakeCatchUpGeneration()
        withHarness("unavailable-storage", overrideStore = store) { h ->
            ShadowLog.clear()
            unavailable.set(true)
            h.dispatchOnMain {
                h.controller.resumePushWakeEpisodeFromLifecycle()
                h.controller.schedulePendingPushWakeCatchUpDrain()
            }
            val noteDone = CompletableDeferred<Unit>()
            h.mainScope.launch {
                h.controller.noteNetworkRecoveryAttempt(3L)
                noteDone.complete(Unit)
            }
            withTimeout(WAIT_MS) { noteDone.await() }
            h.awaitSettled()
            assertEquals(0, h.ensureRuntimeCalls.get())
            assertTrue(ShadowLog.getLogsForTag("PushTokenStorage").any { it.msg == "lifecycle_work_deferred" })

            unavailable.set(false)
            assertEquals(originalGen, store.pendingPushWakeCatchUpGeneration())
        }
    }

    /** Holds process-wide [PushTokenStore.LOCK] on a background thread across [block]. */
    private suspend fun withPushTokenStoreLockHeld(block: suspend (lockStillHeld: () -> Boolean) -> Unit) {
        val acquired = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stillHeld = AtomicBoolean(false)
        val expiredEarly = AtomicBoolean(false)
        val holder =
            Thread {
                synchronized(PushTokenStore.LOCK) {
                    stillHeld.set(true)
                    acquired.countDown()
                    if (!release.await(LOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS)) expiredEarly.set(true)
                    stillHeld.set(false)
                }
            }.apply { start() }
        try {
            assertTrue(acquired.await(WAIT_MS, TimeUnit.MILLISECONDS))
            block { stillHeld.get() }
            assertTrue("PushTokenStore.LOCK must stay held across Main check", stillHeld.get())
        } finally {
            release.countDown()
            holder.join(WAIT_MS)
        }
        assertFalse("PushTokenStore.LOCK safety timeout expired prematurely", expiredEarly.get())
    }

    /** Builds an isolated single-thread Main + Storage harness around [PushWakeRecoveryController]. */
    private fun withHarness(
        name: String,
        overrideStore: PushTokenStore? = null,
        block: suspend (Harness) -> Unit,
    ) = runBlocking {
        val mainThreadRef = AtomicReference<Thread>()
        val mainExec = Executors.newSingleThreadExecutor { Thread(it, "main-$name").also(mainThreadRef::set) }
        val storageExec = Executors.newSingleThreadExecutor { Thread(it, "storage-$name") }
        val ready = CountDownLatch(1).also { latch -> mainExec.execute { latch.countDown() } }
        assertTrue(ready.await(WAIT_MS, TimeUnit.MILLISECONDS))
        val mainDispatcher = mainExec.asCoroutineDispatcher()
        val storageDispatcher = storageExec.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher + CoroutineExceptionHandler { _, _ -> })
        val rawPrefs = app.getSharedPreferences("offload-$name", Context.MODE_PRIVATE).apply { edit().clear().commit() }
        val recorder = MainThreadAccessRecorder(checkNotNull(mainThreadRef.get()))
        val store = overrideStore ?: PushTokenStore(recorder.wrap(rawPrefs))
        val scheduleCalls = AtomicInteger()
        val ensureCalls = AtomicInteger()
        val host = TestHost()
        val controller =
            PushWakeRecoveryController(
                pushTokenStore = store,
                pushWakeStorageDispatcher = storageDispatcher,
                pushWakeNowMs = { 1_000L },
                schedulePushWakeRecovery = { scheduleCalls.incrementAndGet() > 0 },
                notificationScope = scope,
                catchUpWindow = NotificationCatchUpWindow(clock = { 1_000L }),
                host = host,
            )
        val harness =
            Harness(store, recorder, mainExec, storageExec, scope, host, scheduleCalls, ensureCalls, controller)
        host.onEnsureRuntime = {
            ensureCalls.incrementAndGet()
            harness.onEnsureRuntime()
        }
        try {
            block(harness)
        } finally {
            runCatching { store.clearPendingPushWakeCatchUp() }
            rawPrefs.edit().clear().commit()
            scope.cancel()
            mainDispatcher.close()
            storageDispatcher.close()
            storageExec.shutdownNow()
            mainExec.shutdownNow()
        }
    }

    private companion object {
        const val STATE_DIR = "src/main/java/dev/ipf/whitenoise/android/state"
        const val WAIT_MS = 5_000L
        const val PING_TIMEOUT_MS = 1_500L
        const val LOCK_TIMEOUT_MS = 15_000L
    }
}

private class Harness(
    val store: PushTokenStore,
    val recorder: MainThreadAccessRecorder,
    private val mainExec: ExecutorService,
    private val storageExec: ExecutorService,
    val mainScope: CoroutineScope,
    val host: TestHost,
    val scheduleCalls: AtomicInteger,
    val ensureRuntimeCalls: AtomicInteger,
    val controller: PushWakeRecoveryController,
) {
    var onEnsureRuntime: suspend () -> Boolean = { true }

    /** Dispatches [action] asynchronously onto the simulated Main thread. */
    fun dispatchOnMain(action: () -> Unit) = mainExec.execute(action)

    /** Finish the owner change before releasing storage. A fast read can resume inline on Main. */
    fun changeOwnerOnMain(change: () -> Unit) {
        mainExec.submit { change() }.get(PING_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    /** Verifies Main responds promptly while [lockStillHeld] stays true. */
    fun assertMainResponsive(lockStillHeld: () -> Boolean) {
        val done = CountDownLatch(1)
        val heldAtPing = AtomicBoolean(false)
        mainExec.execute {
            heldAtPing.set(lockStillHeld())
            done.countDown()
        }
        assertTrue("Main stalled on PushTokenStore.LOCK", done.await(PING_TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertTrue("PushTokenStore.LOCK released before Main ping finished", heldAtPing.get())
    }

    /** Flushes Main and Storage executors so yielded completion follow-ups settle. */
    fun awaitSettled() {
        repeat(3) {
            flushExecutor(mainExec)
            flushExecutor(storageExec)
        }
        flushExecutor(mainExec)
    }

    /** Waits for one queued task on [executor] to run. */
    private fun flushExecutor(executor: ExecutorService) {
        val done = CountDownLatch(1)
        executor.execute { done.countDown() }
        assertTrue(done.await(WAIT_MS, TimeUnit.MILLISECONDS))
    }

    private companion object {
        const val WAIT_MS = 5_000L
        const val PING_TIMEOUT_MS = 1_500L
    }
}

private class TestHost : PushWakeRecoveryHost {
    override var activeAccountRef: String? = "account-a"
    override var runtimeGeneration: Int = 1
    override var phase: AppPhase = AppPhase.Ready
    override var appInForeground: Boolean = true
    override var bootstrapCompleted: Boolean = true
    override var networkNotificationRecoverySuppressed: Boolean = false
    override var validatedConnectivityRecoveryGeneration: Long = 1L
    var isNetworkRecoveryActive: () -> Boolean = { false }
    override val networkRecoveryActive: Boolean get() = isNetworkRecoveryActive()
    var recoveryGeneration: Long = 1L
    var onEnsureRuntime: suspend () -> Boolean = { true }

    private val stubMarmot: MarmotInterface =
        Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
            _,
            method,
            _,
            ->
            when (method.name) {
                "catchUpAccounts", CATCH_UP_WITH_ID_METHOD, "catchUpAccountsWithId" -> 0UL
                else -> error("Unexpected call: ${method.name}")
            }
        } as MarmotInterface

    private val netGen: Long get() = validatedConnectivityRecoveryGeneration
    private val allowed: Boolean get() = !networkNotificationRecoverySuppressed

    /** Returns the captured network generation. */
    override fun captureNetworkGeneration(): Long = netGen

    /** Checks whether [generation] matches the active network generation. */
    override fun isNetworkGenerationCurrent(generation: Long): Boolean = generation == netGen

    /** No-op startup readiness hook for unit tests. */
    override fun recordStartupRelayCatchUpReady() = Unit

    /** Executes native catch-up against the stub Marmot interface. */
    override suspend fun <T> marmotTransfer(
        traceSection: String,
        block: suspend MarmotInterface.() -> T,
    ): T = stubMarmot.block()

    /** Returns the current notification runtime recovery generation. */
    override fun notificationRuntimeRecoveryGeneration(): Long = recoveryGeneration

    /** Checks whether recovery is unsuppressed and [generation] is still current. */
    override fun notificationRuntimeRecoveryAllowed(generation: Long): Boolean = isAllowed(generation)

    /** Evaluates whether recovery is unsuppressed for [gen]. */
    private fun isAllowed(gen: Long): Boolean = allowed && gen == recoveryGeneration

    /** Delegates push-drain runtime startup to the test callback. */
    override suspend fun ensureNotificationRuntimeStartedAndAwaitPushDrain(): Boolean = onEnsureRuntime()

    /** Delegates runtime startup to the test callback. */
    override suspend fun ensureNotificationRuntimeStarted(): Boolean = onEnsureRuntime()

    /** Reports native push sync as succeeded in unit tests. */
    override suspend fun syncNativePushRegistrationIfEnabled(): Boolean = true
}

private class MainThreadAccessRecorder(
    private val mainThread: Thread,
) {
    val armed = AtomicBoolean(false)
    val totalAccesses = AtomicInteger()
    val onMainThread = CopyOnWriteArrayList<String>()

    /** Wraps [preferences] to record all accesses while armed and flag any on [mainThread]. */
    fun wrap(preferences: SharedPreferences): SharedPreferences =
        Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) {
            _,
            method,
            args,
            ->
            if (armed.get()) {
                totalAccesses.incrementAndGet()
                if (Thread.currentThread() === mainThread) {
                    onMainThread += "${method.name}(${(args?.firstOrNull() as? String).orEmpty()})"
                }
            }
            try {
                method.invoke(preferences, *(args ?: emptyArray()))
            } catch (failure: InvocationTargetException) {
                throw failure.targetException
            }
        } as SharedPreferences
}
