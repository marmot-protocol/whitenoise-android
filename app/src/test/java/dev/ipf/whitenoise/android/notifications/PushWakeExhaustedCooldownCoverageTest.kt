package dev.ipf.whitenoise.android.notifications

import android.app.Application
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
import dev.ipf.whitenoise.android.state.PushWakeRecoveryController
import dev.ipf.whitenoise.android.state.PushWakeRecoveryHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val START_MS = 1_000_000L
private const val COOLDOWN_MS = 240_000L
private const val WAIT_MS = 5_000L

/**
 * A wake, unlock or network return during the four-minute exhausted cooldown reopens one episode when the cooldown
 * ends, and that episode runs a real native catch-up (#6391). Spent work with no such edge stays parked, so a failing
 * device never re-arms itself. Runs the real WorkManager database, scheduler, worker contract, recovery controller
 * and encrypted push store, with a controllable wall clock and a counting native catch-up.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PushWakeExhaustedCooldownCoverageTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val context: Context
        get() = RuntimeEnvironment.getApplication()
    private val clock = AtomicLong(START_MS)
    private val nativeCatchUps = AtomicInteger()
    private val runtimeStarts = AtomicInteger()
    private val runningWorkers = AtomicInteger()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val releaseNative = CountDownLatch(1)

    @Volatile
    private var onNativeCatchUp: () -> Unit = {}
    private lateinit var store: PushTokenStore
    private lateinit var controller: PushWakeRecoveryController
    private lateinit var manager: WorkManager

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
                pushWakeNowMs = clock::get,
                schedulePushWakeRecovery = { schedule() },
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

    /** Wakes during the cooldown queue one successor, timed for its end, that runs one real catch-up then. */
    @Test
    fun wakesDuringTheCooldownRunOneCatchUpWhenItEnds() =
        runBlocking {
            val cooldownEndsAt = spendBudget()
            for (beforeEnd in listOf(200_000L, 150_000L, 100_000L)) {
                clock.set(cooldownEndsAt - beforeEnd)
                assertEquals(PushWakeDispatch.Scheduled, coordinator().receive(PushWakePriority.High))
            }

            val queued = unfinished().single()
            assertEquals(WorkInfo.State.ENQUEUED, queued.state)
            assertEquals(200_000L, queued.initialDelayMillis)
            assertEquals(0, nativeCatchUps.get())

            clock.set(cooldownEndsAt)
            runDueWorkAndSettle()

            assertEquals(1, nativeCatchUps.get())
            assertFalse(store.pushWakeCatchUpPending())
            assertEquals(0, store.pushWakeAttempts())
        }

    /** An unlock or network return during the cooldown reopens one episode when it ends, as a wake does. */
    @Test
    fun lifecycleEdgeDuringTheCooldownRunsOneCatchUpWhenItEnds() =
        runBlocking {
            val cooldownEndsAt = spendBudget()
            clock.set(cooldownEndsAt - 60_000L)

            controller.resumePushWakeEpisodeFromLifecycle()
            // The edge schedules durable work before its independent drain starts the runtime.
            awaitCondition { runtimeStarts.get() == 1 && !controller.isDrainActive() }

            assertEquals(60_000L, unfinished().single().initialDelayMillis)
            assertEquals(0, nativeCatchUps.get())

            clock.set(cooldownEndsAt)
            runDueWorkAndSettle()

            assertEquals(1, nativeCatchUps.get())
            assertFalse(store.pushWakeCatchUpPending())
        }

    /**
     * Spent work with no external edge during its cooldown stays parked: internal scheduling during and after the
     * cooldown (app start, service stop) queues nothing, and a stray worker run after it does no native work.
     */
    @Test
    fun spentWorkWithoutAnEdgeDuringTheCooldownStaysParked() =
        runBlocking {
            val cooldownEndsAt = spendBudget()
            clock.set(cooldownEndsAt - 10_000L)
            assertTrue(schedule())
            assertTrue(unfinished().isEmpty())

            clock.set(cooldownEndsAt)
            assertTrue(schedule())
            assertTrue(unfinished().isEmpty())
            enqueueStrayWorker()
            runDueWorkAndSettle()

            assertEquals(0, nativeCatchUps.get())
            assertEquals(PUSH_WAKE_MAX_ATTEMPTS, store.pushWakeAttempts())
            assertTrue(store.pushWakeCatchUpPending())
        }

    /**
     * Interleaving: the final attempt reserves the last unit and pre-sets the cooldown, a wake lands while its native
     * call is held, then that call fails. The wake's successor starts when the attempt ends, hands off to one successor
     * timed for the cooldown, and that one catches up once the cooldown ends.
     */
    @Test
    fun wakeDuringAFailingFinalAttemptRunsOneCatchUpAfterTheCooldown() =
        runBlocking {
            holdFinalAttempt(failing = true)
            assertEquals(PushWakeDispatch.Scheduled, coordinator().receive(PushWakePriority.Normal))
            assertEquals(WorkInfo.State.BLOCKED, unfinished().single { it.state != WorkInfo.State.RUNNING }.state)

            releaseNative.countDown()
            awaitCondition {
                unfinished().none { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.BLOCKED }
            }
            val cooldownEndsAt = clock.get() + store.pushWakeRetryDelay(clock.get())
            assertTrue(cooldownEndsAt > clock.get())
            runDueWorkAndSettle(initialDelayMet = false)
            assertEquals(1, nativeCatchUps.get())

            val timed = unfinished().single()
            assertEquals(cooldownEndsAt - clock.get(), timed.initialDelayMillis)

            onNativeCatchUp = {}
            clock.set(cooldownEndsAt)
            runDueWorkAndSettle()

            assertEquals(2, nativeCatchUps.get())
            assertFalse(store.pushWakeCatchUpPending())
            assertEquals(0, store.pushWakeAttempts())
        }

    /**
     * Interleaving: a wake lands while the final attempt's native call is held, then that call succeeds. The newer
     * wake's catch-up starts as soon as the attempt ends, without waiting out the cooldown the attempt pre-set.
     */
    @Test
    fun wakeDuringASucceedingFinalAttemptCatchesUpAtOnce() =
        runBlocking {
            holdFinalAttempt(failing = false)
            coordinator().receive(PushWakePriority.Normal)

            releaseNative.countDown()
            awaitCondition { unfinished().none { it.state == WorkInfo.State.RUNNING } }
            assertEquals(0L, unfinished().single().initialDelayMillis)
            runDueWorkAndSettle(initialDelayMet = false)

            assertEquals(2, nativeCatchUps.get())
            assertFalse(store.pushWakeCatchUpPending())
            assertEquals(0, store.pushWakeAttempts())
        }

    /**
     * Interleaving: the final attempt runs outside WorkManager (the service or the app owns it), a wake during it
     * queues a successor timed for the cooldown, then that attempt succeeds. The next wake pulls the queued successor
     * forward, so neither wake waits out the cooldown the attempt pre-set.
     */
    @Test
    fun successOutsideWorkManagerPullsTheCooldownSuccessorForward() =
        runBlocking {
            failAllButTheFinalAttempt()
            assertTrue(store.claimPushWakeAttempt(clock.get()) != null)
            assertEquals(PushWakeDispatch.Scheduled, coordinator().receive(PushWakePriority.High))
            assertEquals(COOLDOWN_MS, unfinished().single().initialDelayMillis)

            assertTrue(store.completePushWakeAttempt())
            assertEquals(PushWakeDispatch.Scheduled, coordinator().receive(PushWakePriority.Normal))
            assertEquals(0L, unfinished().single().initialDelayMillis)
            runDueWorkAndSettle(initialDelayMet = false)

            assertEquals(1, nativeCatchUps.get())
            assertFalse(store.pushWakeCatchUpPending())
        }

    /**
     * Interleaving: one queued request fails four runs through WorkManager retries and spends the budget, then a wake
     * lands during the cooldown. The failed final run parks instead of retrying, so the wake queues its own successor
     * rather than joining a retry that the run cap would end unread, and the catch-up runs once the cooldown ends.
     */
    @Test
    fun fourFailedRunsOfOneRequestStillServeAWakeDuringTheCooldown() =
        runBlocking {
            onNativeCatchUp = { throw IOException("relay unavailable") }
            assertTrue(store.recordPendingPushWakeCatchUp())
            assertTrue(schedule())
            failRuns(unfinished().single().id, PUSH_WAKE_MAX_ATTEMPTS)
            assertEquals(PUSH_WAKE_MAX_ATTEMPTS, nativeCatchUps.get())
            val cooldownEndsAt = clock.get() + store.pushWakeRetryDelay(clock.get())
            assertTrue(cooldownEndsAt > clock.get())

            clock.set(cooldownEndsAt - 100_000L)
            assertEquals(PushWakeDispatch.Scheduled, coordinator().receive(PushWakePriority.High))
            assertEquals(100_000L, unfinished().single().initialDelayMillis)

            onNativeCatchUp = {}
            clock.set(cooldownEndsAt)
            runDueWorkAndSettle()

            assertEquals(PUSH_WAKE_MAX_ATTEMPTS + 1, nativeCatchUps.get())
            assertFalse(store.pushWakeCatchUpPending())
            assertEquals(0, store.pushWakeAttempts())
        }

    /**
     * Interleaving: one queued request fails three runs, then the system stops its fourth run after it reserved the
     * final attempt, so WorkManager requeues it at the run cap. A wake during the cooldown appends its own successor
     * behind that capped request with no delay, since WorkManager would count one from the capped request's exit.
     * The capped request exits partway through the cooldown without reading the store, the successor hands off to
     * one due exactly when the cooldown ends, and that one catches up once.
     */
    @Test
    fun aWakeNeverJoinsARequestRequeuedAtTheRunCap() =
        runBlocking {
            onNativeCatchUp = { throw IOException("relay unavailable") }
            assertTrue(store.recordPendingPushWakeCatchUp())
            assertTrue(schedule())
            val request = unfinished().single().id
            failRuns(request, PUSH_WAKE_MAX_ATTEMPTS - 1)
            val started = CompletableDeferred<Unit>()
            onNativeCatchUp = {
                started.complete(Unit)
                releaseNative.await(WAIT_MS, TimeUnit.MILLISECONDS)
                throw IOException("relay unavailable")
            }
            clock.addAndGet(store.pushWakeRetryDelay(clock.get()))
            val driver = checkNotNull(WorkManagerTestInitHelper.getTestDriver(context))
            driver.setAllConstraintsMet(request)
            withTimeout(WAIT_MS) { started.await() }
            driver.stopRunningWorkWithReason(request, WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY)
            releaseNative.countDown()
            awaitCondition { manager.getWorkInfoById(request).get()?.state == WorkInfo.State.ENQUEUED }
            assertEquals(PUSH_WAKE_MAX_ATTEMPTS, manager.getWorkInfoById(request).get()?.runAttemptCount)
            assertEquals(PUSH_WAKE_MAX_ATTEMPTS, store.pushWakeAttempts())
            val cooldownEndsAt = clock.get() + store.pushWakeRetryDelay(clock.get())

            clock.set(cooldownEndsAt - 150_000L)
            assertEquals(PushWakeDispatch.Scheduled, coordinator().receive(PushWakePriority.High))
            val successor = unfinished().single { it.id != request }
            assertEquals(WorkInfo.State.BLOCKED, successor.state)
            assertEquals(0L, successor.initialDelayMillis)

            clock.set(cooldownEndsAt - 100_000L)
            runDueWorkAndSettle()
            awaitCondition { unfinished().singleOrNull()?.id == successor.id }
            runDueWorkAndSettle()
            assertEquals(cooldownEndsAt, unfinished().single().nextScheduleTimeMillis)
            assertEquals(PUSH_WAKE_MAX_ATTEMPTS, nativeCatchUps.get())

            onNativeCatchUp = {}
            clock.set(cooldownEndsAt)
            runDueWorkAndSettle()

            assertEquals(PUSH_WAKE_MAX_ATTEMPTS + 1, nativeCatchUps.get())
            assertFalse(store.pushWakeCatchUpPending())
        }

    /** Fails [runs] runs of one queued [request] through WorkManager retries, each spending one durable attempt. */
    private suspend fun failRuns(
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

    /** Spends the four-attempt budget through the store and returns when the resulting cooldown ends. */
    private fun spendBudget(): Long {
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
    private fun failAllButTheFinalAttempt() {
        assertTrue(store.recordPendingPushWakeCatchUp())
        repeat(PUSH_WAKE_MAX_ATTEMPTS - 1) {
            assertTrue(store.claimPushWakeAttempt(clock.get()) != null)
            assertTrue(store.deferPushWakeRetry(clock.get()))
            clock.addAndGet(store.pushWakeRetryDelay(clock.get()))
        }
    }

    /** Spends three attempts, then runs a worker whose fourth attempt holds inside the native catch-up. */
    private suspend fun holdFinalAttempt(failing: Boolean) {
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
    private fun enqueueStrayWorker() {
        manager
            .enqueueUniqueWork(
                PushWakeRecoveryScheduler.WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                pushWakeWorkRequest(false, 34),
            ).result
            .get()
    }

    /** The FCM callback boundary with no process owner, so every wake goes to durable work. */
    private fun coordinator() =
        PushWakeRecoveryCoordinator(
            store = store,
            acceptOwner = { false },
            startService = { false },
            schedule = { schedule(expedited = it) },
            nowMs = clock::get,
        )

    /** The production scheduler against the test WorkManager, on the test clock. */
    private fun schedule(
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
                                    schedule = { schedule(caller = id) },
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
                check(method.name == "catchUpAccounts") { "Unexpected native call: ${method.name}" }
                nativeCatchUps.incrementAndGet()
                onNativeCatchUp()
            } as MarmotInterface
        return object : PushWakeRecoveryHost {
            override val activeAccountRef = "personal"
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
    private fun unfinished(): List<WorkInfo> {
        val infos = manager.getWorkInfosForUniqueWork(PushWakeRecoveryScheduler.WORK_NAME).get()
        return infos.filter { !it.state.isFinished }
    }

    /**
     * Meets the network constraint, and optionally the initial delay, of every queued item, then waits until each of
     * them finishes. The wall clock that decides the cooldown is the scenario's [clock], not WorkManager's.
     */
    private suspend fun runDueWorkAndSettle(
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

    /** Waits for asynchronous WorkManager and coroutine settlement, never for the cooldown itself. */
    private suspend fun awaitCondition(condition: () -> Boolean) {
        withTimeout(WAIT_MS) { while (!condition()) delay(10L) }
    }
}
