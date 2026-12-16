package dev.ipf.whitenoise.android.state

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.notifications.NotificationCatchUpWindow
import dev.ipf.whitenoise.android.notifications.PushTokenPreferences
import dev.ipf.whitenoise.android.notifications.PushTokenStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
import kotlin.coroutines.CoroutineContext

internal const val OFFLOAD_WAIT_MS = 5_000L
internal const val OFFLOAD_MAIN_PING_TIMEOUT_MS = 1_500L
private const val LOCK_HOLDER_SAFETY_TIMEOUT_MS = 15_000L
private const val GEN_KEY = "pending_push_wake_catch_up_generation"

/** Holds process-wide [PushTokenStore.LOCK] on a background thread and fails if the safety timeout expires. */
internal suspend fun withPushTokenStoreLockHeld(block: suspend (lockStillHeld: () -> Boolean) -> Unit) {
    val acquired = CountDownLatch(1)
    val release = CountDownLatch(1)
    val stillHeld = AtomicBoolean(false)
    val releasedPrematurely = AtomicBoolean(false)
    val holder =
        Thread(
            {
                synchronized(PushTokenStore.LOCK) {
                    stillHeld.set(true)
                    acquired.countDown()
                    val releasedCleanly = release.await(LOCK_HOLDER_SAFETY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    if (!releasedCleanly) releasedPrematurely.set(true)
                    stillHeld.set(false)
                }
            },
            "push-token-lock-holder",
        ).apply { start() }
    try {
        assertTrue(
            "background thread must acquire PushTokenStore.LOCK",
            acquired.await(OFFLOAD_WAIT_MS, TimeUnit.MILLISECONDS),
        )
        block { stillHeld.get() }
        assertTrue("PushTokenStore.LOCK must still be held when Main checks finish", stillHeld.get())
    } finally {
        release.countDown()
        holder.join(OFFLOAD_WAIT_MS)
    }
    assertFalse("PushTokenStore.LOCK holder safety timeout expired prematurely", releasedPrematurely.get())
}

/** Creates an isolated single-thread Main + single-thread Storage harness around real production classes. */
internal fun withOffloadHarness(
    app: Application,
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
    assertTrue(mainReady.await(OFFLOAD_WAIT_MS, TimeUnit.MILLISECONDS))

    val storageExecutor =
        Executors.newSingleThreadExecutor { task -> Thread(task, "test-storage-$prefsName") }
    val baseMainDispatcher = mainExecutor.asCoroutineDispatcher()
    val mainDispatcher = wrapMainDispatcher(baseMainDispatcher, interceptMainDispatch)
    val storageDispatcher = storageExecutor.asCoroutineDispatcher()
    val uncaughtErrors = CopyOnWriteArrayList<Throwable>()
    val exceptionHandler = CoroutineExceptionHandler { _, error -> uncaughtErrors += error }
    val mainScope = CoroutineScope(SupervisorJob() + mainDispatcher + exceptionHandler)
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
    val harness = createOffloadHarness(dispatchers, rawPrefs, overrideStore, uncaughtErrors)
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

/** Wires a real [NotificationNetworkRecoveryCoordinator] to the harness controller on Main. */
internal fun buildReconnectCoordinator(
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

/** Builds encrypted push preferences backed by a toggleable unavailable AES key. */
internal fun unavailableKeyPushPreferences(
    app: Application,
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

/** Assembles the real [PushWakeRecoveryController] and its mutable test host. */
private fun createOffloadHarness(
    dispatchers: HarnessDispatchers,
    rawPrefs: SharedPreferences,
    overrideStore: PushTokenStore?,
    uncaughtErrors: CopyOnWriteArrayList<Throwable>,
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
            counters = HarnessCounters(scheduleCalls, ensureRuntimeCalls, uncaughtErrors),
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

internal data class HarnessDispatchers(
    val mainThread: Thread,
    val mainExecutor: ExecutorService,
    val storageExecutor: ExecutorService,
    val mainScope: CoroutineScope,
    val storageDispatcher: CoroutineDispatcher,
)

internal data class HarnessCounters(
    val scheduleCalls: AtomicInteger,
    val ensureRuntimeCalls: AtomicInteger,
    val uncaughtErrors: CopyOnWriteArrayList<Throwable>,
)

internal class OffloadTestHarness(
    val store: PushTokenStore,
    val recorder: MainThreadPreferenceAccessRecorder,
    private val dispatchers: HarnessDispatchers,
    val host: MutablePushWakeRecoveryHost,
    private val counters: HarnessCounters,
    val controller: PushWakeRecoveryController,
) {
    val mainScope: CoroutineScope get() = dispatchers.mainScope
    val scheduleCalls: AtomicInteger get() = counters.scheduleCalls
    val ensureRuntimeCalls: AtomicInteger get() = counters.ensureRuntimeCalls
    val uncaughtErrors: CopyOnWriteArrayList<Throwable> get() = counters.uncaughtErrors
    var onEnsureRuntime: suspend () -> Boolean = { true }

    /** Submits [action] asynchronously on the simulated Main thread without blocking the caller. */
    fun dispatchOnMain(action: () -> Unit) {
        dispatchers.mainExecutor.execute(action)
    }

    /** Runs [action] synchronously on the simulated Main thread and propagates any failure. */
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
        assertTrue("Main thread blocked while running action", done.await(OFFLOAD_WAIT_MS, TimeUnit.MILLISECONDS))
        failure.get()?.let { throw it }
    }

    /** Proves Main responded while [lockStillHeld] remained true throughout the ping. */
    fun assertMainResponsiveWhileLockHeld(lockStillHeld: () -> Boolean) {
        val responded = CountDownLatch(1)
        val lockHeldAtPing = AtomicBoolean(false)
        dispatchers.mainExecutor.execute {
            lockHeldAtPing.set(lockStillHeld())
            responded.countDown()
        }
        assertTrue(
            "Main thread stalled on PushTokenStore.LOCK",
            responded.await(OFFLOAD_MAIN_PING_TIMEOUT_MS, TimeUnit.MILLISECONDS),
        )
        assertTrue("PushTokenStore.LOCK was released before Main ping completed", lockHeldAtPing.get())
    }

    /** Waits until all queued tasks on the single-thread storage executor have completed. */
    fun awaitStorageIdle() {
        val flushed = CountDownLatch(1)
        dispatchers.storageExecutor.execute { flushed.countDown() }
        assertTrue(flushed.await(OFFLOAD_WAIT_MS, TimeUnit.MILLISECONDS))
    }

    /** Waits until all queued tasks on the single-thread Main executor have completed. */
    fun awaitMainIdle() {
        val flushed = CountDownLatch(1)
        dispatchers.mainExecutor.execute { flushed.countDown() }
        assertTrue(flushed.await(OFFLOAD_WAIT_MS, TimeUnit.MILLISECONDS))
    }

    /** Flushes Main -> Storage -> Main cycles so yielded completion follow-ups settle completely. */
    fun awaitSettled() {
        repeat(3) {
            awaitMainIdle()
            awaitStorageIdle()
        }
        awaitMainIdle()
    }
}

internal class MutablePushWakeRecoveryHost : PushWakeRecoveryHost {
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

/** Proves a suspended schedule probe that actually observed gen 1 is rejected after gen 1 ack. */
internal suspend fun assertStaleGenerationOneRejectedAfterAck(app: Application) {
    val armedCapture = AtomicBoolean(false)
    val observedGeneration = AtomicLong(-1L)
    val holdNextMainResume = AtomicBoolean(false)
    val resumeHeld = CountDownLatch(1)
    val heldResume = AtomicReference<Runnable?>()
    val basePrefs = app.getSharedPreferences("offload-ack-gen1", Context.MODE_PRIVATE)
    basePrefs.edit().clear().commit()
    val store =
        PushTokenStore(
            object : SharedPreferences by basePrefs {
                override fun getLong(
                    key: String?,
                    defValue: Long,
                ): Long {
                    val value = basePrefs.getLong(key, defValue)
                    if (key == GEN_KEY && armedCapture.compareAndSet(true, false)) {
                        observedGeneration.set(value)
                        holdNextMainResume.set(true)
                    }
                    return value
                }
            },
        )
    // Seed BEFORE arming capture so seeding cannot arm holdNextMainResume prematurely.
    assertTrue(store.recordPendingPushWakeCatchUp())

    try {
        withOffloadHarness(
            app = app,
            prefsName = "offload-ack-gen1-unused",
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
            armedCapture.set(true)
            harness.runOnMain { harness.controller.schedulePendingPushWakeCatchUpDrain() }
            assertTrue(resumeHeld.await(OFFLOAD_WAIT_MS, TimeUnit.MILLISECONDS))
            assertEquals(1L, observedGeneration.get())

            assertTrue(harness.controller.drainPendingPushWakeCatchUpIfNeeded())
            assertFalse(store.pushWakeCatchUpPending())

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

/** Proves gen 1 ack completing after a probe already read gen 2 preserves and drains gen 2. */
internal suspend fun assertFreshGenerationTwoPreservedAfterGenerationOneAck(app: Application) {
    val basePrefs = app.getSharedPreferences("offload-ack-gen2", Context.MODE_PRIVATE)
    basePrefs.edit().clear().commit()
    val armedProbe = AtomicBoolean(false)
    val observedProbeGen = AtomicLong(-1L)
    val holdProbeResume = AtomicBoolean(false)
    val probeHeld = CountDownLatch(1)
    val heldProbeResume = AtomicReference<Runnable?>()
    val store =
        PushTokenStore(
            object : SharedPreferences by basePrefs {
                override fun getLong(
                    key: String?,
                    defValue: Long,
                ): Long {
                    val value = basePrefs.getLong(key, defValue)
                    if (key == GEN_KEY && armedProbe.compareAndSet(true, false)) {
                        observedProbeGen.set(value)
                        holdProbeResume.set(true)
                    }
                    return value
                }
            },
        )
    assertTrue(store.recordPendingPushWakeCatchUp())
    assertTrue(store.clearPendingPushWakeCatchUp(1L))
    assertTrue(store.recordPendingPushWakeCatchUp())
    assertEquals(2L, store.pendingPushWakeCatchUpGeneration())

    try {
        withOffloadHarness(
            app = app,
            prefsName = "offload-ack-gen2-unused",
            overrideStore = store,
            interceptMainDispatch = { runnable ->
                if (holdProbeResume.compareAndSet(true, false)) {
                    heldProbeResume.set(runnable)
                    probeHeld.countDown()
                    true
                } else {
                    false
                }
            },
        ) { harness ->
            val genTwoDrained = CompletableDeferred<Unit>()
            harness.onEnsureRuntime = {
                val ok = harness.controller.drainPendingPushWakeCatchUpIfNeeded()
                if (ok) genTwoDrained.complete(Unit)
                ok
            }
            armedProbe.set(true)
            harness.runOnMain { harness.controller.schedulePendingPushWakeCatchUpDrain() }
            assertTrue(probeHeld.await(OFFLOAD_WAIT_MS, TimeUnit.MILLISECONDS))
            assertEquals(2L, observedProbeGen.get())

            harness.controller.drainSchedulerForTest().invalidatePendingScheduleForGeneration(1L)

            harness.runOnMain { checkNotNull(heldProbeResume.get()).run() }
            withTimeout(OFFLOAD_WAIT_MS) { genTwoDrained.await() }
            assertEquals(1, harness.ensureRuntimeCalls.get())
            assertFalse(store.pushWakeCatchUpPending())
        }
    } finally {
        basePrefs.edit().clear().commit()
    }
}

/** Verifies suppression during attempt 4's suspended onRecoveryAttemptStarted preserves the edge. */
internal suspend fun assertSuppressionDuringAttemptFourPreservesEdge(harness: OffloadTestHarness) {
    val suppressed = AtomicBoolean(false)
    val attemptFourStarted = CompletableDeferred<Unit>()
    val releaseAttemptFour = CompletableDeferred<Unit>()
    val outboundWakes = AtomicInteger()
    val receiverChecks = AtomicInteger()
    val catchUps = AtomicInteger()
    val exhausted = AtomicInteger()
    val drainCompletions = AtomicInteger()
    val recoveredAfterResume = CompletableDeferred<Unit>()
    val startedHooks = AtomicInteger()
    val coordinator =
        NotificationNetworkRecoveryCoordinator(
            scope = harness.mainScope,
            shouldContinue = { !suppressed.get() },
            wakeDurableOutbound = {
                outboundWakes.incrementAndGet()
                true
            },
            ensureNotificationReceiverActive = {
                receiverChecks.incrementAndGet()
                true
            },
            catchUpAccounts = {
                if (catchUps.incrementAndGet() <= 3) {
                    AccountCatchUpResult(AccountCatchUpOutcome.Failed)
                } else {
                    recoveredAfterResume.complete(Unit)
                    AccountCatchUpResult(AccountCatchUpOutcome.Succeeded)
                }
            },
            awaitRetry = { _, _ -> },
            onDrainCompleted = { drainCompletions.incrementAndGet() },
            onRecoveryAttemptStarted = {
                if (startedHooks.incrementAndGet() == 4) {
                    attemptFourStarted.complete(Unit)
                    releaseAttemptFour.await()
                }
            },
            onRecoveryExhausted = { _, _ -> exhausted.incrementAndGet() },
            diagnostics = testRecoveryDiagnostics(nowMillis = { 0L }),
        )

    harness.runOnMain { coordinator.noteNetworkRestored(7L) }
    withTimeout(OFFLOAD_WAIT_MS) { attemptFourStarted.await() }
    suppressed.set(true)
    releaseAttemptFour.complete(Unit)
    harness.awaitMainIdle()

    assertEquals(3, catchUps.get())
    assertEquals(3, receiverChecks.get())
    assertEquals(1, outboundWakes.get())
    assertEquals(0, exhausted.get())
    assertEquals(0, drainCompletions.get())

    suppressed.set(false)
    harness.runOnMain { coordinator.resumeIfPending() }
    withTimeout(OFFLOAD_WAIT_MS) { recoveredAfterResume.await() }
    harness.awaitMainIdle()
    assertEquals(0, exhausted.get())
    assertEquals(1, drainCompletions.get())
}

/** Verifies a newer edge arriving during suspended onRecoveryAttemptStarted supersedes the old edge. */
internal suspend fun assertNewerEdgeDuringAttemptStartSupersedesOldEdge(harness: OffloadTestHarness) {
    val edgeSevenHook = CompletableDeferred<Unit>()
    val releaseEdgeSevenHook = CompletableDeferred<Unit>()
    val catchUpEdges = CopyOnWriteArrayList<Long>()
    val completed = CompletableDeferred<Unit>()
    val activeEdge = AtomicLong(0L)
    val coordinator =
        NotificationNetworkRecoveryCoordinator(
            scope = harness.mainScope,
            shouldContinue = { true },
            wakeDurableOutbound = { true },
            ensureNotificationReceiverActive = { true },
            catchUpAccounts = {
                catchUpEdges += activeEdge.get()
                completed.complete(Unit)
                AccountCatchUpResult(AccountCatchUpOutcome.Succeeded)
            },
            awaitRetry = { _, _ -> },
            onDrainCompleted = {},
            onRecoveryAttemptStarted = { generation ->
                activeEdge.set(generation)
                if (generation == 7L) {
                    edgeSevenHook.complete(Unit)
                    releaseEdgeSevenHook.await()
                }
            },
            diagnostics = testRecoveryDiagnostics(nowMillis = { 0L }),
        )

    harness.runOnMain { coordinator.noteNetworkRestored(7L) }
    withTimeout(OFFLOAD_WAIT_MS) { edgeSevenHook.await() }
    harness.runOnMain { coordinator.noteNetworkRestored(8L) }
    releaseEdgeSevenHook.complete(Unit)
    withTimeout(OFFLOAD_WAIT_MS) { completed.await() }
    assertEquals(listOf(8L), catchUpEdges.toList())
}

/** Reads the controller's internal drain scheduler without exposing a test-only production API. */
private fun PushWakeRecoveryController.drainSchedulerForTest(): PushWakeDrainScheduler =
    javaClass
        .getDeclaredField("drainScheduler")
        .apply { isAccessible = true }
        .get(this) as PushWakeDrainScheduler

/** Records every [SharedPreferences] access occurring on [mainThread] while armed. */
internal class MainThreadPreferenceAccessRecorder(
    private val mainThread: Thread,
) {
    val armed = AtomicBoolean(false)
    val totalAccesses = AtomicInteger()
    val onMainThread = CopyOnWriteArrayList<String>()

    /** Wraps [preferences] so any Main-thread read or edit is captured. */
    fun wrap(preferences: SharedPreferences): SharedPreferences =
        Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, arguments ->
            if (armed.get()) {
                totalAccesses.incrementAndGet()
                if (Thread.currentThread() === mainThread) {
                    val key = arguments?.firstOrNull() as? String
                    onMainThread += "${method.name}(${key.orEmpty()})"
                }
            }
            try {
                method.invoke(preferences, *(arguments ?: emptyArray()))
            } catch (failure: InvocationTargetException) {
                throw failure.targetException
            }
        } as SharedPreferences
}
