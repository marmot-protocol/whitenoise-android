package dev.ipf.whitenoise.android.state

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.requiredSection
import dev.ipf.whitenoise.android.notifications.NotificationCatchUpWindow
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.notifications.PushTokenPreferences
import dev.ipf.whitenoise.android.notifications.PushTokenStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.security.GeneralSecurityException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.coroutines.CoroutineContext

/**
 * Enforces that unlock, reconnect, and independent drain completion never acquire
 * [PushTokenStore.LOCK] or read push storage synchronously on Main (#5388).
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
        withHarness("resume-lock") { harness ->
            assertTrue(harness.store.recordPendingPushWakeCatchUp())
            val drained = CompletableDeferred<Unit>()
            harness.onEnsureRuntime = {
                val succeeded = harness.controller.drainPendingPushWakeCatchUpIfNeeded()
                if (succeeded) drained.complete(Unit)
                succeeded
            }

            // Hold PushTokenStore.LOCK across resumePushWakeEpisodeFromLifecycle() on Main.
            withPushTokenStoreLockHeld {
                harness.recorder.armed.set(true)
                harness.runOnMain { harness.controller.resumePushWakeEpisodeFromLifecycle() }
                harness.assertMainResponsiveWhileLockHeld()
            }
            withTimeout(WAIT_MS) { drained.await() }
            harness.recorder.armed.set(false)

            assertFalse(harness.store.pushWakeCatchUpPending())
            assertTrue(harness.scheduleCalls.get() > 0)
            assertEquals(emptyList<String>(), harness.recorder.onMainThread.toList())
        }

    /** Direct drain scheduling never acquires PushTokenStore.LOCK on Main and executes once released. */
    @Test
    fun schedulePendingPushWakeCatchUpDrainDoesNotAcquirePushTokenStoreLockOnMain() =
        withHarness("schedule-lock") { harness ->
            assertTrue(harness.store.recordPendingPushWakeCatchUp())
            val drained = CompletableDeferred<Unit>()
            harness.onEnsureRuntime = {
                val succeeded = harness.controller.drainPendingPushWakeCatchUpIfNeeded()
                if (succeeded) drained.complete(Unit)
                succeeded
            }

            withPushTokenStoreLockHeld {
                harness.recorder.armed.set(true)
                harness.runOnMain { harness.controller.schedulePendingPushWakeCatchUpDrain() }
                harness.assertMainResponsiveWhileLockHeld()
            }
            withTimeout(WAIT_MS) { drained.await() }
            harness.recorder.armed.set(false)

            assertFalse(harness.store.pushWakeCatchUpPending())
            assertEquals(1, harness.ensureRuntimeCalls.get())
            assertEquals(emptyList<String>(), harness.recorder.onMainThread.toList())
        }

    /** Drain completion follow-up never acquires PushTokenStore.LOCK on Main and drains a newer wake. */
    @Test
    fun drainCompletionFollowUpDoesNotAcquirePushTokenStoreLockOnMain() =
        withHarness("completion-lock") { harness ->
            assertTrue(harness.store.recordPendingPushWakeCatchUp())
            val firstDrainCompleted = CompletableDeferred<Unit>()
            val secondDrainCompleted = CompletableDeferred<Unit>()
            val lockHeld = CountDownLatch(1)
            val releaseLock = CountDownLatch(1)
            var lockThread: Thread? = null

            harness.onEnsureRuntime = {
                val call = harness.ensureRuntimeCalls.get()
                if (call == 1) {
                    assertTrue(harness.controller.drainPendingPushWakeCatchUpIfNeeded())
                    // Background thread acquires PushTokenStore.LOCK, records generation 2, and holds the lock
                    // while drainJob completes on Main.
                    lockThread =
                        Thread(
                            {
                                synchronized(PushTokenStore.LOCK) {
                                    harness.store.recordPendingPushWakeCatchUp()
                                    lockHeld.countDown()
                                    releaseLock.await(WAIT_MS, TimeUnit.MILLISECONDS)
                                }
                            },
                            "push-lock-holder-completion",
                        ).apply { start() }
                    assertTrue(lockHeld.await(WAIT_MS, TimeUnit.MILLISECONDS))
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
                harness.runOnMain { harness.controller.schedulePendingPushWakeCatchUpDrain() }
                withTimeout(WAIT_MS) { firstDrainCompleted.await() }
                // Wait briefly for drainJob.invokeOnCompletion to run on Main while LOCK is still held.
                harness.assertMainResponsiveWhileLockHeld()
                assertEquals(1, harness.ensureRuntimeCalls.get())
                releaseLock.countDown()
                withTimeout(WAIT_MS) { secondDrainCompleted.await() }
                harness.recorder.armed.set(false)

                assertEquals(2, harness.ensureRuntimeCalls.get())
                assertFalse(harness.store.pushWakeCatchUpPending())
                assertEquals(emptyList<String>(), harness.recorder.onMainThread.toList())
            } finally {
                releaseLock.countDown()
                lockThread?.join(WAIT_MS)
            }
        }

    /** Reconnect recovery reads wake generation off-main before catch-up and preserves circuit exhaustion rules. */
    @Test
    fun noteNetworkRecoveryAttemptDoesNotAcquirePushTokenStoreLockOnMainAndPreservesCircuitOrdering() =
        withHarness("reconnect-lock") { harness ->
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

            val coordinator =
                buildReconnectCoordinator(
                    harness = harness,
                    catchUpAttempts = catchUpAttempts,
                    currentEdge = currentEdge,
                    firstEdgeSettled = firstEdgeSettled,
                )
            harness.host.isNetworkRecoveryActive = { coordinator.isActive() }

            withPushTokenStoreLockHeld {
                harness.recorder.armed.set(true)
                harness.runOnMain { coordinator.noteNetworkRestored(7L) }
                harness.assertMainResponsiveWhileLockHeld()
                // Catch-up must wait for the off-main generation read to record ownership first.
                assertEquals(0, catchUpAttempts.get())
            }

            withTimeout(WAIT_MS) { firstEdgeSettled.await() }
            harness.awaitStorageIdle()
            harness.awaitMainIdle()
            assertEquals(4, catchUpAttempts.get())
            assertEquals(
                "exhausted reconnect must block an extra independent drain for the same wake generation",
                0,
                independentDrains.get(),
            )

            // A newer wake recorded during attempt 4 of edge 8 must hand off to exactly one independent drain.
            currentEdge.set(8L)
            harness.host.validatedConnectivityRecoveryGeneration = 8L
            harness.runOnMain { coordinator.noteNetworkRestored(8L) }
            withTimeout(WAIT_MS) { secondDrainDone.await() }
            harness.recorder.armed.set(false)

            assertEquals(8, catchUpAttempts.get())
            assertEquals(1, independentDrains.get())
            assertFalse(harness.store.pushWakeCatchUpPending())
            assertEquals(emptyList<String>(), harness.recorder.onMainThread.toList())
        }

    /** Unavailable Keystore storage defers unlock, reconnect, and schedule checks without crashing or losing wakes. */
    @Test
    fun storageUnavailableDefersUnlockReconnectAndDrainScheduleWithoutCrash() =
        runBlocking {
            val unavailable = AtomicBoolean(false)
            val store = PushTokenStore(unavailableKeyPreferences("offload-unavailable-key", unavailable))
            assertTrue(store.recordPendingPushWakeCatchUp())
            val originalGeneration = store.pendingPushWakeCatchUpGeneration()

            withHarness("storage-unavailable", overrideStore = store) { harness ->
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
                withTimeout(WAIT_MS) { noteDone.await() }
                harness.awaitStorageIdle()

                assertEquals(0, harness.ensureRuntimeCalls.get())
                assertTrue(
                    ShadowLog.getLogsForTag("PushTokenStorage").any { it.msg == "lifecycle_work_deferred" },
                )

                unavailable.set(false)
                assertEquals(originalGeneration, store.pendingPushWakeCatchUpGeneration())
                val recovered = CompletableDeferred<Unit>()
                harness.onEnsureRuntime = {
                    val ok = harness.controller.drainPendingPushWakeCatchUpIfNeeded()
                    if (ok) recovered.complete(Unit)
                    ok
                }
                harness.runOnMain { harness.controller.schedulePendingPushWakeCatchUpDrain() }
                withTimeout(WAIT_MS) { recovered.await() }
                assertFalse(store.pushWakeCatchUpPending())
            }
        }

    /** A concurrent wake acknowledgement supersedes an in-flight off-main schedule read. */
    @Test
    fun concurrentAcknowledgementSupersedesInFlightScheduleRead() =
        runBlocking {
            val readObserved = AtomicBoolean(false)
            val holdNextMainResume = AtomicBoolean(false)
            val resumeHeld = CountDownLatch(1)
            val heldResume = AtomicReference<Runnable?>()
            val basePrefs = app.getSharedPreferences("offload-ack-race", Context.MODE_PRIVATE)
            basePrefs.edit().clear().commit()
            val store =
                PushTokenStore(
                    object : SharedPreferences by basePrefs {
                        override fun getLong(
                            key: String?,
                            defValue: Long,
                        ): Long {
                            val value = basePrefs.getLong(key, defValue)
                            val isTargetKey = key == "pending_push_wake_catch_up_generation"
                            if (isTargetKey && readObserved.compareAndSet(false, true)) {
                                holdNextMainResume.set(true)
                            }
                            return value
                        }
                    },
                )
            assertTrue(store.recordPendingPushWakeCatchUp())

            try {
                withHarness(
                    prefsName = "offload-ack-race-unused",
                    overrideStore = store,
                    interceptMainDispatch = { runnable ->
                        if (holdNextMainResume.compareAndSet(true, false)) {
                            heldResume.set(runnable)
                            resumeHeld.countDown()
                            true
                        } else {
                            false
                        }
                    },
                ) { harness ->
                    harness.runOnMain { harness.controller.schedulePendingPushWakeCatchUpDrain() }
                    assertTrue(resumeHeld.await(WAIT_MS, TimeUnit.MILLISECONDS))

                    // Acknowledge generation 1 after the schedule read returned 1, before it resumes on Main.
                    assertTrue(harness.controller.drainPendingPushWakeCatchUpIfNeeded())
                    assertFalse(store.pushWakeCatchUpPending())

                    // Now resume the stale schedule probe on Main and verify it is dropped.
                    harness.runOnMain { checkNotNull(heldResume.get()).run() }
                    harness.awaitStorageIdle()
                    harness.awaitMainIdle()

                    assertEquals(0, harness.scheduleCalls.get())
                    assertEquals(0, harness.ensureRuntimeCalls.get())
                }
            } finally {
                basePrefs.edit().clear().commit()
            }
        }

    /** Teardown, account switch, and runtime replacement drop stale off-main schedule, resume, and reconnect reads. */
    @Test
    fun teardownAccountSwitchAndRuntimeReplacementDropStaleOffMainReads() =
        withHarness("stale-owner-drops") { harness ->
            assertTrue(harness.store.recordPendingPushWakeCatchUp())

            // 1. cancelDrainAndJoin cancels an in-flight schedule read blocked on PushTokenStore.LOCK.
            val cancelDone = CompletableDeferred<Unit>()
            withPushTokenStoreLockHeld {
                harness.runOnMain { harness.controller.schedulePendingPushWakeCatchUpDrain() }
                harness.assertMainResponsiveWhileLockHeld()
                val cancelEntered = CountDownLatch(1)
                harness.mainScope.launch {
                    cancelEntered.countDown()
                    harness.controller.cancelDrainAndJoin()
                    cancelDone.complete(Unit)
                }
                assertTrue(cancelEntered.await(WAIT_MS, TimeUnit.MILLISECONDS))
                harness.assertMainResponsiveWhileLockHeld()
            }
            withTimeout(WAIT_MS) { cancelDone.await() }
            harness.awaitStorageIdle()
            harness.awaitMainIdle()
            assertEquals(0, harness.scheduleCalls.get())
            assertEquals(0, harness.ensureRuntimeCalls.get())

            // 2. Account switch while schedule read is blocked drops the stale result.
            withPushTokenStoreLockHeld {
                harness.runOnMain { harness.controller.schedulePendingPushWakeCatchUpDrain() }
                harness.assertMainResponsiveWhileLockHeld()
                harness.runOnMain { harness.host.activeAccountRef = "account-b" }
            }
            harness.awaitStorageIdle()
            harness.awaitMainIdle()
            assertEquals(0, harness.scheduleCalls.get())
            assertEquals(0, harness.ensureRuntimeCalls.get())

            // 3. Runtime replacement while resumePushWakeEpisodeFromLifecycle() is blocked drops stale resume.
            withPushTokenStoreLockHeld {
                harness.runOnMain { harness.controller.resumePushWakeEpisodeFromLifecycle() }
                harness.assertMainResponsiveWhileLockHeld()
                harness.runOnMain { harness.host.runtimeGeneration += 1 }
            }
            harness.awaitStorageIdle()
            harness.awaitMainIdle()
            assertEquals(0, harness.scheduleCalls.get())
            assertEquals(0, harness.ensureRuntimeCalls.get())

            // 4. Runtime replacement while noteNetworkRecoveryAttempt() is blocked drops stale circuit note.
            val noteDone = CompletableDeferred<Unit>()
            withPushTokenStoreLockHeld {
                harness.mainScope.launch {
                    harness.controller.noteNetworkRecoveryAttempt(networkGeneration = 15L)
                    noteDone.complete(Unit)
                }
                harness.assertMainResponsiveWhileLockHeld()
                harness.runOnMain { harness.host.runtimeGeneration += 1 }
            }
            withTimeout(WAIT_MS) { noteDone.await() }
            harness.runOnMain { harness.controller.noteNetworkRecoveryExhausted(networkGeneration = 15L) }
            // Since the stale note for generation 15 was dropped, edge 15 is NOT exhausted in the circuit.
            harness.host.validatedConnectivityRecoveryGeneration = 15L
            val drainedAfterStaleDrop = CompletableDeferred<Unit>()
            harness.onEnsureRuntime = {
                val ok = harness.controller.drainPendingPushWakeCatchUpIfNeeded()
                if (ok) drainedAfterStaleDrop.complete(Unit)
                ok
            }
            harness.runOnMain { harness.controller.schedulePendingPushWakeCatchUpDrain() }
            withTimeout(WAIT_MS) { drainedAfterStaleDrop.await() }
            assertEquals(1, harness.ensureRuntimeCalls.get())
        }

    /** Structural gate keeps every pendingPushWakeCatchUpGeneration read off Main across recovery files. */
    @Test
    fun structuralGateKeepsPendingPushWakeGenerationOffMain() {
        val controller = appModuleSource("$STATE_DIR/PushWakeRecoveryController.kt")
        val scheduler = appModuleSource("$STATE_DIR/PushWakeDrainScheduler.kt")
        val networkRecovery = appModuleSource("$STATE_DIR/NotificationNetworkRecovery.kt")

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

        val noteAttempt = controller.functionBody("noteNetworkRecoveryAttempt")
        assertTrue(
            "noteNetworkRecoveryAttempt must be suspend and read generation off-main",
            "suspend fun noteNetworkRecoveryAttempt" in controller &&
                "readPendingPushWakeGenerationOffMain()" in noteAttempt,
        )

        val evaluateDrain = scheduler.functionBody("evaluateDrain")
        assertTrue(
            "drainJob completion must enqueue off-main follow-up without reading storage inline",
            "enqueueAfterDrainFollowUp(" in evaluateDrain &&
                "observePushState" !in evaluateDrain,
        )

        assertTrue(
            "NotificationNetworkRecoveryCoordinator.onRecoveryAttemptStarted must be suspend",
            "private val onRecoveryAttemptStarted: suspend (generation: Long) -> Unit" in networkRecovery,
        )
    }

    /** Wires a real NotificationNetworkRecoveryCoordinator to the harness controller on Main. */
    private fun buildReconnectCoordinator(
        harness: OffloadTestHarness,
        catchUpAttempts: AtomicInteger,
        currentEdge: AtomicLong,
        firstEdgeSettled: CompletableDeferred<Unit>,
    ): NotificationNetworkRecoveryCoordinator =
        NotificationNetworkRecoveryCoordinator(
            scope = harness.mainScope,
            shouldContinue = { !harness.host.networkNotificationRecoverySuppressed },
            wakeDurableOutbound = { true },
            ensureNotificationReceiverActive = { true },
            catchUpAccounts = {
                val attempt = catchUpAttempts.incrementAndGet()
                // On edge 8 attempt 4, simulate an off-main FCM wake landing during the final attempt.
                if (currentEdge.get() == 8L && attempt == 8) {
                    withContext(Dispatchers.IO) { harness.store.recordPendingPushWakeCatchUp() }
                }
                AccountCatchUpResult(AccountCatchUpOutcome.Failed)
            },
            awaitRetry = { _, _ -> },
            onDrainCompleted = {
                harness.controller.schedulePendingPushWakeCatchUpDrain()
                if (currentEdge.get() == 7L) firstEdgeSettled.complete(Unit)
            },
            onRecoveryAttemptStarted = { networkGeneration ->
                harness.controller.noteNetworkRecoveryAttempt(networkGeneration)
            },
            onRecoveryExhausted = { networkGeneration, _ ->
                harness.controller.noteNetworkRecoveryExhausted(networkGeneration)
            },
            diagnostics = testRecoveryDiagnostics(nowMillis = { 0L }),
        )

    /** Holds process-wide PushTokenStore.LOCK on a background thread across [block]. */
    private suspend fun withPushTokenStoreLockHeld(block: suspend () -> Unit) {
        val acquired = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder =
            Thread(
                {
                    synchronized(PushTokenStore.LOCK) {
                        acquired.countDown()
                        release.await(WAIT_MS, TimeUnit.MILLISECONDS)
                    }
                },
                "push-token-lock-holder",
            ).apply { start() }
        try {
            assertTrue(
                "background thread must acquire PushTokenStore.LOCK",
                acquired.await(WAIT_MS, TimeUnit.MILLISECONDS),
            )
            block()
        } finally {
            release.countDown()
            holder.join(WAIT_MS)
        }
    }

    /** Creates an isolated single-thread Main + single-thread Storage harness around real production classes. */
    private fun withHarness(
        prefsName: String,
        overrideStore: PushTokenStore? = null,
        interceptMainDispatch: ((Runnable) -> Boolean)? = null,
        block: suspend (OffloadTestHarness) -> Unit,
    ) = runBlocking {
        val mainThreadRef = AtomicReference<Thread>()
        val mainExecutor =
            Executors.newSingleThreadExecutor { task ->
                Thread(task, "test-main-$prefsName").also(mainThreadRef::set)
            }
        val mainReady = CountDownLatch(1)
        mainExecutor.execute { mainReady.countDown() }
        assertTrue(mainReady.await(WAIT_MS, TimeUnit.MILLISECONDS))

        val storageExecutor =
            Executors.newSingleThreadExecutor { task -> Thread(task, "test-storage-$prefsName") }
        val baseMainDispatcher = mainExecutor.asCoroutineDispatcher()
        val mainDispatcher = wrapMainDispatcher(baseMainDispatcher, interceptMainDispatch)
        val storageDispatcher = storageExecutor.asCoroutineDispatcher()
        val mainScope = CoroutineScope(SupervisorJob() + mainDispatcher)
        val rawPrefs = app.getSharedPreferences("offload-$prefsName", Context.MODE_PRIVATE)
        rawPrefs.edit().clear().commit()
        val dispatchers =
            HarnessDispatchers(
                mainThread = checkNotNull(mainThreadRef.get()),
                mainExecutor = mainExecutor,
                storageExecutor = storageExecutor,
                mainScope = mainScope,
                storageDispatcher = storageDispatcher,
            )
        val harness = createHarness(dispatchers, rawPrefs, overrideStore)
        try {
            block(harness)
        } finally {
            runCatching { harness.store.clearPendingPushWakeCatchUp() }
            rawPrefs.edit().clear().commit()
            mainScope.cancel()
            baseMainDispatcher.close()
            storageDispatcher.close()
            storageExecutor.shutdownNow()
            mainExecutor.shutdownNow()
        }
    }

    /** Wraps the Main dispatcher when a test needs to pause resumption from off-main storage. */
    private fun wrapMainDispatcher(
        delegate: CoroutineDispatcher,
        interceptMainDispatch: ((Runnable) -> Boolean)?,
    ): CoroutineDispatcher =
        if (interceptMainDispatch == null) {
            delegate
        } else {
            object : CoroutineDispatcher() {
                override fun dispatch(
                    context: CoroutineContext,
                    block: Runnable,
                ) {
                    if (!interceptMainDispatch(block)) {
                        delegate.dispatch(context, block)
                    }
                }
            }
        }

    /** Assembles the real PushWakeRecoveryController and its test host for one scenario. */
    private fun createHarness(
        dispatchers: HarnessDispatchers,
        rawPrefs: SharedPreferences,
        overrideStore: PushTokenStore?,
    ): OffloadTestHarness {
        val recorder = MainThreadPreferenceAccessRecorder(dispatchers.mainThread)
        val store = overrideStore ?: PushTokenStore(recorder.wrap(rawPrefs))
        val scheduleCalls = AtomicInteger()
        val ensureRuntimeCalls = AtomicInteger()
        val host = MutablePushWakeRecoveryHost()
        val harness =
            OffloadTestHarness(
                store = store,
                recorder = recorder,
                dispatchers = dispatchers,
                host = host,
                scheduleCalls = scheduleCalls,
                ensureRuntimeCalls = ensureRuntimeCalls,
                controller =
                    PushWakeRecoveryController(
                        pushTokenStore = store,
                        pushWakeStorageDispatcher = dispatchers.storageDispatcher,
                        pushWakeNowMs = { 1_000L },
                        schedulePushWakeRecovery = {
                            scheduleCalls.incrementAndGet()
                            true
                        },
                        notificationScope = dispatchers.mainScope,
                        catchUpWindow = NotificationCatchUpWindow(clock = { 1_000L }),
                        host = host,
                    ),
            )
        host.onEnsureRuntime = {
            ensureRuntimeCalls.incrementAndGet()
            harness.onEnsureRuntime()
        }
        return harness
    }

    private data class HarnessDispatchers(
        val mainThread: Thread,
        val mainExecutor: java.util.concurrent.ExecutorService,
        val storageExecutor: java.util.concurrent.ExecutorService,
        val mainScope: CoroutineScope,
        val storageDispatcher: CoroutineDispatcher,
    )

    /** Builds encrypted push preferences backed by a toggleable unavailable AES key. */
    private fun unavailableKeyPreferences(
        name: String,
        unavailable: AtomicBoolean,
    ): PushTokenPreferences {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return PushTokenPreferences(
            KeystoreSecureStore(
                app,
                name,
                object : SecureStoreKeyProvider {
                    override fun secretKey(): SecretKey {
                        if (unavailable.get()) throw GeneralSecurityException("scripted unavailable key")
                        return key
                    }
                },
            ),
            PushTokenStore.LOCK,
        )
    }

    private class OffloadTestHarness(
        val store: PushTokenStore,
        val recorder: MainThreadPreferenceAccessRecorder,
        private val dispatchers: HarnessDispatchers,
        val host: MutablePushWakeRecoveryHost,
        val scheduleCalls: AtomicInteger,
        val ensureRuntimeCalls: AtomicInteger,
        val controller: PushWakeRecoveryController,
    ) {
        val mainScope: CoroutineScope get() = dispatchers.mainScope
        var onEnsureRuntime: suspend () -> Boolean = { true }

        /** Runs [action] synchronously on the simulated Main thread. */
        fun runOnMain(action: () -> Unit) {
            val done = CountDownLatch(1)
            val failure = AtomicReference<Throwable?>()
            dispatchers.mainExecutor.execute {
                try {
                    action()
                } catch (error: Throwable) {
                    failure.set(error)
                } finally {
                    done.countDown()
                }
            }
            assertTrue("Main thread blocked while running action", done.await(WAIT_MS, TimeUnit.MILLISECONDS))
            failure.get()?.let { throw it }
        }

        /** Proves Main is not blocked waiting on a held lock. */
        fun assertMainResponsiveWhileLockHeld() {
            val responded = CountDownLatch(1)
            dispatchers.mainExecutor.execute { responded.countDown() }
            assertTrue(
                "Main thread stalled on PushTokenStore.LOCK",
                responded.await(MAIN_PING_TIMEOUT_MS, TimeUnit.MILLISECONDS),
            )
        }

        /** Waits until all queued tasks on the single-thread storage executor have completed. */
        fun awaitStorageIdle() {
            val flushed = CountDownLatch(1)
            dispatchers.storageExecutor.execute { flushed.countDown() }
            assertTrue(flushed.await(WAIT_MS, TimeUnit.MILLISECONDS))
        }

        /** Waits until all queued tasks on the single-thread Main executor have completed. */
        fun awaitMainIdle() {
            val flushed = CountDownLatch(1)
            dispatchers.mainExecutor.execute { flushed.countDown() }
            assertTrue(flushed.await(WAIT_MS, TimeUnit.MILLISECONDS))
        }
    }

    private class MutablePushWakeRecoveryHost : PushWakeRecoveryHost {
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
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, _ ->
                if (method.name == "catchUpAccounts") {
                    Unit
                } else {
                    error("Unexpected MarmotInterface call: ${method.name}")
                }
            } as MarmotInterface

        private val currentNetGen: Long get() = validatedConnectivityRecoveryGeneration
        private val recoveryActive: Boolean get() = !networkNotificationRecoverySuppressed

        private fun isRecoveryAllowed(gen: Long): Boolean = recoveryActive && gen == recoveryGeneration

        override fun captureNetworkGeneration(): Long = currentNetGen

        override fun isNetworkGenerationCurrent(generation: Long): Boolean = generation == currentNetGen

        override fun recordStartupRelayCatchUpReady() = Unit

        override suspend fun <T> marmotIo(
            traceSection: String,
            block: suspend MarmotInterface.() -> T,
        ): T = stubMarmot.block()

        override fun notificationRuntimeRecoveryGeneration(): Long = recoveryGeneration

        override fun notificationRuntimeRecoveryAllowed(generation: Long): Boolean = isRecoveryAllowed(generation)

        override suspend fun ensureNotificationRuntimeStartedAndAwaitPushDrain(): Boolean = onEnsureRuntime()

        override suspend fun ensureNotificationRuntimeStarted(): Boolean = onEnsureRuntime()

        override suspend fun syncNativePushRegistrationIfEnabled(): Boolean = true
    }

    /** Records every SharedPreferences access occurring on [mainThread] while armed. */
    private class MainThreadPreferenceAccessRecorder(
        private val mainThread: Thread,
    ) {
        val armed = AtomicBoolean(false)
        val onMainThread = CopyOnWriteArrayList<String>()

        /** Wraps [preferences] so any Main-thread read or edit is captured. */
        fun wrap(preferences: SharedPreferences): SharedPreferences =
            Proxy.newProxyInstance(
                SharedPreferences::class.java.classLoader,
                arrayOf(SharedPreferences::class.java),
            ) { _, method, arguments ->
                if (armed.get() && Thread.currentThread() === mainThread) {
                    val key = arguments?.firstOrNull() as? String
                    onMainThread += "${method.name}(${key.orEmpty()})"
                }
                try {
                    method.invoke(preferences, *(arguments ?: emptyArray()))
                } catch (failure: InvocationTargetException) {
                    throw failure.targetException
                }
            } as SharedPreferences
    }

    private companion object {
        const val STATE_DIR = "src/main/java/dev/ipf/whitenoise/android/state"
        const val WAIT_MS = 5_000L
        const val MAIN_PING_TIMEOUT_MS = 1_500L
    }
}
