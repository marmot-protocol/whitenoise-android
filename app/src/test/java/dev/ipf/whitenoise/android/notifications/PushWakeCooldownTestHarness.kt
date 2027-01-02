package dev.ipf.whitenoise.android.notifications

import android.content.Context
import androidx.work.Configuration
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.CATCH_UP_WITH_ID_METHOD
import dev.ipf.whitenoise.android.state.PushWakeRecoveryController
import dev.ipf.whitenoise.android.state.PushWakeRecoveryHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.robolectric.RuntimeEnvironment
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared scenario for the exhausted-cooldown coverage: the real WorkManager database, scheduler, worker contract,
 * recovery controller and encrypted push store, with a controllable wall clock and a counting native catch-up.
 */
abstract class PushWakeCooldownTestHarness {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    protected val context: Context
        get() = RuntimeEnvironment.getApplication()
    protected val clock = AtomicLong(START_MS)
    protected val nativeCatchUps = AtomicInteger()
    protected val runtimeStarts = AtomicInteger()
    private val runningWorkers = AtomicInteger()
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    protected val releaseNative = CountDownLatch(1)
    protected val controllerSchedules = AtomicInteger()
    protected val admissionHeld = CompletableDeferred<Unit>()

    /** How many of the workers' next enqueues WorkManager rejects, as the production scheduler reports a failed one. */
    protected val rejectedWorkerEnqueues = AtomicInteger()

    /** What the recovery host reports as the app's foreground state. */
    @Volatile
    protected var foreground = false

    /** Once set, holds the controller's next clock read, the one a lifecycle admission makes, until it opens. */
    @Volatile
    protected var holdNextAdmission: CountDownLatch? = null

    @Volatile
    protected var onNativeCatchUp: () -> Unit = {}
    protected lateinit var store: PushTokenStore
    internal lateinit var controller: PushWakeRecoveryController
    protected lateinit var manager: WorkManager

    /**
     * Wires one recovery controller and a test WorkManager whose worker runs the production worker contract. Both
     * read the scenario's clock, so a request's next schedule time is comparable with the stored cooldown.
     */
    @Before
    fun setUp() {
        store = PushTokenStore.create(context)
        controller =
            PushWakeRecoveryController(
                pushTokenStore = store,
                pushWakeStorageDispatcher = Dispatchers.Unconfined,
                pushWakeNowMs = ::controllerNow,
                schedulePushWakeRecovery = { schedule().also { controllerSchedules.incrementAndGet() } },
                notificationScope = scope,
                catchUpWindow = NotificationCatchUpWindow(clock = clock::get),
                host = recoveryHost(),
            )
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration
                .Builder()
                .setExecutor(SynchronousExecutor())
                .setWorkerFactory(workerFactory())
                .setClock { clock.get() }
                .build(),
        )
        manager = WorkManager.getInstance(context)
    }

    /**
     * Releases a held native call and cancels work, then waits for every worker body to return, so no worker outlives
     * its scenario or schedules into the next one's WorkManager.
     */
    @After
    fun tearDown() {
        releaseNative.countDown()
        manager.cancelAllWork().result.get()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
        while (runningWorkers.get() > 0 && System.nanoTime() < deadline) Thread.sleep(10L)
        scope.cancel()
        store.clearPendingPushWakeCatchUp()
        assertEquals("a worker outlived its scenario", 0, runningWorkers.get())
    }

    /** Fails [runs] runs of one queued [request] through WorkManager retries, each spending one durable attempt. */
    protected suspend fun failRuns(
        request: UUID,
        runs: Int,
    ) {
        val driver = checkNotNull(WorkManagerTestInitHelper.getTestDriver(context))
        repeat(runs) {
            val attempts = store.pushWakeAttempts()
            clock.addAndGet(store.pushWakeRetryDelay(clock.get()))
            driver.setAllConstraintsMet(request)
            awaitCondition {
                store.pushWakeAttempts() == attempts + 1 &&
                    manager.getWorkInfoById(request).get()?.state != WorkInfo.State.RUNNING
            }
        }
    }

    /** Runs [request] once more without moving the scenario clock, so a backoff it waits on is still pending. */
    protected suspend fun runOnceWithoutMovingTheClock(request: UUID) {
        val driver = checkNotNull(WorkManagerTestInitHelper.getTestDriver(context))
        val runs = checkNotNull(manager.getWorkInfoById(request).get()).runAttemptCount
        driver.setAllConstraintsMet(request)
        awaitCondition {
            val info = manager.getWorkInfoById(request).get()
            info != null && info.runAttemptCount > runs && info.state != WorkInfo.State.RUNNING
        }
        awaitWorkerBodies()
    }

    /**
     * Fails three runs of one queued request, then fails the final attempt outside WorkManager, as the app or the
     * service would, while that request waits to retry. Returns the request, with the cooldown just started.
     */
    protected suspend fun spendFinalAttemptBesideARetriedRequest(): UUID {
        onNativeCatchUp = { throw IOException("relay unavailable") }
        assertTrue(store.recordPendingPushWakeCatchUp())
        assertTrue(schedule())
        val request = unfinished().single().id
        failRuns(request, PUSH_WAKE_MAX_ATTEMPTS - 1)
        clock.addAndGet(store.pushWakeRetryDelay(clock.get()))
        assertTrue(runCatching { controller.runPushWakeRecoveryAttempt() }.isFailure)
        assertEquals(COOLDOWN_MS, store.pushWakeRetryDelay(clock.get()))
        return request
    }

    /** Spends the four-attempt budget through the store and returns when the resulting cooldown ends. */
    protected fun spendBudget(): Long {
        assertTrue(store.recordPendingPushWakeCatchUp())
        repeat(PUSH_WAKE_MAX_ATTEMPTS) { attempt ->
            if (attempt > 0) clock.addAndGet(store.pushWakeRetryDelay(clock.get()))
            assertTrue(store.claimPushWakeAttempt(clock.get()) != null)
            assertTrue(store.deferPushWakeRetry(clock.get()))
        }
        assertEquals(COOLDOWN_MS, store.pushWakeRetryDelay(clock.get()))
        return clock.get() + COOLDOWN_MS
    }

    /** Records a wake and fails every attempt but the last, leaving the clock where the final attempt may start. */
    protected fun failAllButTheFinalAttempt() {
        assertTrue(store.recordPendingPushWakeCatchUp())
        repeat(PUSH_WAKE_MAX_ATTEMPTS - 1) {
            assertTrue(store.claimPushWakeAttempt(clock.get()) != null)
            assertTrue(store.deferPushWakeRetry(clock.get()))
            clock.addAndGet(store.pushWakeRetryDelay(clock.get()))
        }
    }

    /** Spends three attempts, then runs a worker whose fourth attempt holds inside the native catch-up. */
    protected suspend fun holdFinalAttempt(failing: Boolean) {
        failAllButTheFinalAttempt()
        val started = CompletableDeferred<Unit>()
        onNativeCatchUp = {
            started.complete(Unit)
            releaseNative.await(WAIT_MS, TimeUnit.MILLISECONDS)
            if (failing) throw IOException("relay unavailable")
        }
        assertTrue(schedule())
        runDueWorkAndSettle(initialDelayMet = false, settle = false)
        withTimeout(WAIT_MS) { started.await() }
        assertEquals(PUSH_WAKE_MAX_ATTEMPTS, store.pushWakeAttempts())
    }

    /** Enqueues a worker outside the scheduler, as an older queued request would be. */
    protected fun enqueueStrayWorker() {
        manager
            .enqueueUniqueWork(
                PushWakeRecoveryScheduler.WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                pushWakeWorkRequest(false, 34),
            ).result
            .get()
    }

    /** The FCM callback boundary with no process owner, so every wake goes to durable work. */
    internal fun coordinator() =
        PushWakeRecoveryCoordinator(
            store = store,
            acceptOwner = { false },
            startService = { false },
            schedule = { schedule(expedited = it) },
            nowMs = clock::get,
        )

    /** The production scheduler against the test WorkManager, on the test clock. */
    protected fun schedule(
        expedited: Boolean = false,
        caller: UUID? = null,
    ): Boolean = PushWakeRecoveryScheduler.schedule(context, expedited, caller, clock::get)

    /** Replaces only the application wiring of [PushWakeRecoveryWorker], keeping its contract and lifecycle real. */
    private fun workerFactory() =
        object : WorkerFactory() {
            /** Builds the push-wake worker around the scenario's controller, store and clock. */
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters,
            ): ListenableWorker? {
                if (workerClassName != PushWakeRecoveryWorker::class.java.name) return null
                return object : CoroutineWorker(appContext, workerParameters) {
                    /**
                     * Runs the production worker contract with this worker's id excluded from in-flight work. It runs
                     * on [Dispatchers.Default], as WorkManager's default worker context does, and never inline on the
                     * test thread: the test WorkManager's serial task executor would queue the worker's own blocking
                     * enqueue behind the task that started it, and the run would deadlock.
                     */
                    override suspend fun doWork(): Result {
                        runningWorkers.incrementAndGet()
                        return try {
                            withContext(Dispatchers.Default) {
                                executePushWakeWork(
                                    runAttemptCount = runAttemptCount,
                                    loadStore = { store },
                                    recoveryAllowed = { controller.pushWakeRecoveryAllowed() },
                                    recover = { controller.runPushWakeRecoveryAttempt() },
                                    schedule = {
                                        rejectedWorkerEnqueues.getAndDecrement() <= 0 && schedule(caller = id)
                                    },
                                    nowMs = clock::get,
                                )
                            }
                        } finally {
                            runningWorkers.decrementAndGet()
                        }
                    }
                }
            }
        }

    /** A background-only host whose runtime start drains the pending wake through a counting native catch-up. */
    private fun recoveryHost(): PushWakeRecoveryHost {
        val marmot =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, _ ->
                check(method.name == CATCH_UP_WITH_ID_METHOD) { "Unexpected native call: ${method.name}" }
                nativeCatchUps.incrementAndGet()
                onNativeCatchUp()
                0UL
            } as MarmotInterface
        return object : PushWakeRecoveryHost {
            override val activeAccountRef = "personal"
            override val runtimeGeneration = 1
            override val phase = AppPhase.Ready
            override val appInForeground get() = foreground
            override val bootstrapCompleted = true
            override val networkNotificationRecoverySuppressed = false
            override val validatedConnectivityRecoveryGeneration = 1L
            override val networkRecoveryActive = false

            override fun captureNetworkGeneration() = 1L

            override fun isNetworkGenerationCurrent(generation: Long) = true

            override fun recordStartupRelayCatchUpReady() = Unit

            /** Runs the catch-up block inline against the counting native proxy. */
            override suspend fun <T> marmotTransfer(
                traceSection: String,
                block: suspend MarmotInterface.() -> T,
            ): T = marmot.block()

            override fun notificationRuntimeRecoveryGeneration() = 1L

            override fun notificationRuntimeRecoveryAllowed(generation: Long) = true

            /** Drains the pending wake as the production runtime start does, throwing as one-shot mode does. */
            override suspend fun ensureNotificationRuntimeStartedAndAwaitPushDrain(): Boolean {
                check(controller.drainPendingPushWakeCatchUpIfNeeded()) { "push wake account catch-up incomplete" }
                return true
            }

            /** Drains the pending wake as the production runtime start does, then counts the start. */
            override suspend fun ensureNotificationRuntimeStarted(): Boolean {
                val drained = controller.drainPendingPushWakeCatchUpIfNeeded()
                runtimeStarts.incrementAndGet()
                return drained
            }

            override suspend fun syncNativePushRegistrationIfEnabled() = true
        }
    }

    /** Reads every unfinished push-wake work item from the real database. */
    protected fun unfinished(): List<WorkInfo> {
        val infos = manager.getWorkInfosForUniqueWork(PushWakeRecoveryScheduler.WORK_NAME).get()
        return infos.filter { !it.state.isFinished }
    }

    /**
     * Meets the network constraint, and optionally the initial delay, of every queued item, then waits until each of
     * them finishes. The wall clock that decides the cooldown is the scenario's [clock], not WorkManager's.
     */
    protected suspend fun runDueWorkAndSettle(
        initialDelayMet: Boolean = true,
        settle: Boolean = true,
    ) {
        val driver = checkNotNull(WorkManagerTestInitHelper.getTestDriver(context))
        val due = unfinished().filter { it.state == WorkInfo.State.ENQUEUED }.map { it.id }
        due.forEach { id ->
            if (initialDelayMet) driver.setInitialDelayMet(id)
            driver.setAllConstraintsMet(id)
        }
        if (settle) {
            awaitCondition {
                due.all { id ->
                    val state = manager.getWorkInfoById(id).get()?.state
                    state?.isFinished == true
                }
            }
        }
    }

    /**
     * Runs each queued item as Android would once its backoff or delay has passed, until no push-wake work is left.
     * No wake arrives in between, so every later attempt comes from work that was already queued.
     */
    protected suspend fun runUntilIdle() {
        val driver = checkNotNull(WorkManagerTestInitHelper.getTestDriver(context))
        repeat(2 * PUSH_WAKE_MAX_ATTEMPTS) {
            val due = unfinished().filter { it.state == WorkInfo.State.ENQUEUED }
            if (due.isEmpty()) return
            clock.addAndGet(store.pushWakeRetryDelay(clock.get()))
            due.forEach { info ->
                driver.setInitialDelayMet(info.id)
                driver.setAllConstraintsMet(info.id)
            }
            awaitCondition { due.all(::ranOnce) }
        }
    }

    /** True once the item [before] describes has finished, or is back in the queue after one more run. */
    private fun ranOnce(before: WorkInfo): Boolean {
        val after = manager.getWorkInfoById(before.id).get() ?: return true
        val requeued = after.state != WorkInfo.State.RUNNING && after.runAttemptCount > before.runAttemptCount
        return after.state.isFinished || requeued
    }

    /** The controller's clock: the scenario's [clock], after waiting once on [holdNextAdmission] when it is set. */
    private fun controllerNow(): Long {
        holdNextAdmission?.let { gate ->
            holdNextAdmission = null
            admissionHeld.complete(Unit)
            gate.await(WAIT_MS, TimeUnit.MILLISECONDS)
        }
        return clock.get()
    }

    /** Waits until every worker body has returned, including one that WorkManager has already stopped. */
    protected suspend fun awaitWorkerBodies() {
        awaitCondition { runningWorkers.get() == 0 }
    }

    /** Waits for asynchronous WorkManager and coroutine settlement, never for the cooldown itself. */
    protected suspend fun awaitCondition(condition: () -> Boolean) {
        withTimeout(WAIT_MS) { while (!condition()) delay(10L) }
    }

    /** The scenario's clock origin, the exhausted cooldown and the bound on each asynchronous settle wait. */
    protected companion object {
        const val START_MS = 1_000_000L
        const val COOLDOWN_MS = 240_000L
        const val WAIT_MS = 5_000L
    }
}
