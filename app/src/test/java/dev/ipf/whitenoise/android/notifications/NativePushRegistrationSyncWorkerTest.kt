package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.content.Context
import androidx.work.Configuration
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.ListenableWorker.Result
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.NotificationSettingsFfi
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.RecordingNativePushFallbackPlatform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies [NativePushRegistrationSyncWorker] and [NativePushRegistrationSyncScheduler]
 * end-to-end across cold bootstrap, transient failures, exhausted backoff replacement,
 * latest-token acknowledgement, passive-recovery guards, and WorkManager bursts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NativePushRegistrationSyncWorkerTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val app: WhiteNoiseApplication
        get() = RuntimeEnvironment.getApplication() as WhiteNoiseApplication

    private var workManagerInitialized = false

    @Before
    fun setUp() {
        BackgroundConnectionPreferences.setEnabledDurably(app, false)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        PushTokenStore.create(app).apply {
            clear()
            clearPendingNativePushRegistrationSync()
        }
    }

    @After
    fun tearDown() {
        NotificationStreamForegroundService.stop(app)
        if (workManagerInitialized) {
            WorkManager
                .getInstance(app)
                .cancelAllWork()
                .result
                .get()
            workManagerInitialized = false
        }
    }

    /** An idle worker never initializes WhiteNoiseAppState or touches MDK. */
    @Test
    fun idleWorkerReturnsSuccessWithoutInitializingAppState() =
        runBlocking {
            assertNull("process must start cold", app.initializedAppState())
            val worker = TestListenableWorkerBuilder<NativePushRegistrationSyncWorker>(app).build()

            val result = worker.doWork()

            assertEquals(Result.success(), result)
            assertNull("idle worker must not construct WhiteNoiseAppState", app.initializedAppState())
        }

    /** A cold worker bootstraps the runtime, upserts the rotated token, and clears the durable marker and attempts. */
    @Test
    fun coldWorkerBootstrapsRuntimeAndSyncsRotatedToken() =
        runBlocking {
            val fixture =
                NotificationBootstrapTestFixture(
                    context = app,
                    accounts = listOf(AccountSummaryFfi("account-a", "id-a", true, false, false, true, false)),
                    initialNotificationSettings = NotificationSettingsFfi("account-a", "id-a", true, true),
                    emitStartupNotification = false,
                    nativePushFallbackPlatform = RecordingNativePushFallbackPlatform(app),
                    pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
                    nativePushCapabilityResolver = { NativePushCapability.Available },
                    fcmTokenReader = { "cold-worker-rotated-token" },
                )
            try {
                val store = PushTokenStore.create(app)
                assertTrue(store.recordRotatedTokenAndPendingSync("cold-worker-rotated-token"))
                assertNull(fixture.appState.notificationDelivery.marmotRuntime)

                val workerApp = NotificationWorkerTestApplication(app, fixture.appState)
                val worker = TestListenableWorkerBuilder<NativePushRegistrationSyncWorker>(workerApp).build()

                val result = pumpingMainLooper { worker.doWork() }

                assertEquals(Result.success(), result)
                assertTrue("cold-worker-rotated-token" in fixture.upsertedPushTokens)
                assertFalse(store.nativePushRegistrationSyncPending())
                assertEquals(0, store.nativePushRegistrationSyncAttempts())
            } finally {
                fixture.close()
            }
        }

    /** Transient push upsert failure returns Result.retry() and preserves the marker until a later attempt succeeds. */
    @Test
    fun transientSyncFailureRetriesAndSucceedsOnNextAttempt() =
        runBlocking {
            val shouldFail = AtomicBoolean(true)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = app,
                    accounts = listOf(AccountSummaryFfi("account-a", "id-a", true, false, false, true, false)),
                    initialNotificationSettings = NotificationSettingsFfi("account-a", "id-a", true, true),
                    emitStartupNotification = false,
                    onUpsertPushRegistration = {
                        if (shouldFail.get()) throw IOException("transient relay outage")
                    },
                    nativePushFallbackPlatform = RecordingNativePushFallbackPlatform(app),
                    pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
                    nativePushCapabilityResolver = { NativePushCapability.Available },
                    fcmTokenReader = { "retry-rotated-token" },
                )
            try {
                val store = PushTokenStore.create(app)
                assertTrue(store.recordRotatedTokenAndPendingSync("retry-rotated-token"))
                val workerApp = NotificationWorkerTestApplication(app, fixture.appState)

                val firstWorker =
                    TestListenableWorkerBuilder<NativePushRegistrationSyncWorker>(workerApp)
                        .setRunAttemptCount(0)
                        .build()
                val firstResult = pumpingMainLooper { firstWorker.doWork() }
                assertEquals(Result.retry(), firstResult)
                assertTrue(
                    "pending sync flag must stay durable across transient failure",
                    store.nativePushRegistrationSyncPending(),
                )
                assertEquals(1, store.nativePushRegistrationSyncAttempts())

                shouldFail.set(false)
                val secondWorker =
                    TestListenableWorkerBuilder<NativePushRegistrationSyncWorker>(workerApp)
                        .setRunAttemptCount(1)
                        .build()
                val secondResult = pumpingMainLooper { secondWorker.doWork() }
                assertEquals(Result.success(), secondResult)
                assertTrue("retry-rotated-token" in fixture.upsertedPushTokens)
                assertFalse(store.nativePushRegistrationSyncPending())
                assertEquals(0, store.nativePushRegistrationSyncAttempts())
            } finally {
                fixture.close()
            }
        }

    /**
     * Real registration path: if token B rotates while token A's upsert is in flight, token A's completion
     * cannot clear the pending marker; the worker retries and upserts token B before clearing it.
     */
    @Test
    fun latestTokenBAcknowledgementPreservesPendingWhileTokenAIsInFlight() =
        runBlocking {
            val sdkToken = AtomicReference("token-A")
            val tokenAStarted = CompletableDeferred<Unit>()
            val releaseTokenA = CompletableDeferred<Unit>()
            val upserts = AtomicInteger(0)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = app,
                    accounts = listOf(AccountSummaryFfi("account-a", "id-a", true, false, false, true, false)),
                    initialNotificationSettings = NotificationSettingsFfi("account-a", "id-a", true, true),
                    emitStartupNotification = false,
                    onUpsertPushRegistration = {
                        if (upserts.incrementAndGet() == 1) {
                            tokenAStarted.complete(Unit)
                            runBlocking { releaseTokenA.await() }
                        }
                    },
                    nativePushFallbackPlatform = RecordingNativePushFallbackPlatform(app),
                    pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
                    nativePushCapabilityResolver = { NativePushCapability.Available },
                    fcmTokenReader = { sdkToken.get() },
                )
            try {
                fixture.bootstrap()
                val store = PushTokenStore.create(app)
                assertTrue(store.recordRotatedTokenAndPendingSync("token-A"))
                val workerApp = NotificationWorkerTestApplication(app, fixture.appState)

                val firstWorker = TestListenableWorkerBuilder<NativePushRegistrationSyncWorker>(workerApp).build()
                val firstRun = async { pumpingMainLooper { firstWorker.doWork() } }
                withTimeout(5_000L) { tokenAStarted.await() }

                sdkToken.set("token-B")
                assertTrue(store.recordRotatedTokenAndPendingSync("token-B"))
                releaseTokenA.complete(Unit)

                assertEquals(Result.retry(), firstRun.await())
                assertTrue(
                    "token-A must not acknowledge token-B's pending sync",
                    store.nativePushRegistrationSyncPending(),
                )

                val secondWorker =
                    TestListenableWorkerBuilder<NativePushRegistrationSyncWorker>(workerApp)
                        .setRunAttemptCount(1)
                        .build()
                assertEquals(Result.success(), pumpingMainLooper { secondWorker.doWork() })
                assertEquals(listOf("token-A", "token-B"), fixture.upsertedPushTokens.toList())
                assertFalse(store.nativePushRegistrationSyncPending())
            } finally {
                releaseTokenA.complete(Unit)
                fixture.close()
            }
        }

    /** Final failed attempt returns Result.success() (never Result.retry()) so WorkManager drops exhausted work. */
    @Test
    fun finalFailedAttemptReturnsSuccessAndPreservesPendingMarker() =
        runTest {
            val store = PushTokenStore.create(app)
            assertTrue(store.recordRotatedTokenAndPendingSync("exhausted-token"))
            repeat(NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS - 1) { attempt ->
                assertEquals(
                    Result.retry(),
                    executeNativePushRegistrationSyncWork(
                        runAttemptCount = attempt,
                        loadStore = { store },
                        syncRegistration = { throw IOException("network error") },
                    ),
                )
            }
            assertEquals(
                Result.success(),
                executeNativePushRegistrationSyncWork(
                    runAttemptCount = NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS - 1,
                    loadStore = { store },
                    syncRegistration = { throw IOException("final failure") },
                ),
            )
            assertEquals(NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS, store.nativePushRegistrationSyncAttempts())
            assertTrue(store.nativePushRegistrationSyncPending())

            assertEquals(
                Result.success(),
                executeNativePushRegistrationSyncWork(
                    runAttemptCount = NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS - 1,
                    loadStore = { throw IOException("final storage failure") },
                    syncRegistration = { error("must not sync") },
                ),
            )
        }

    /**
     * Datawav #5465 regression: rotating to token B while token A's final attempt (runAttemptCount = 3)
     * is queued in backoff must replace the older-generation request with a fresh runAttemptCount = 0
     * request so token B's first transient failure returns Result.retry() instead of exhausting.
     */
    @Test
    fun rotationDuringFinalBackoffReplacesOlderGenerationAndPreservesRetryForNewToken() =
        runBlocking {
            val store = PushTokenStore.create(app)
            assertTrue(store.recordRotatedTokenAndPendingSync("token-A"))
            val genA = store.nativePushRegistrationSyncGeneration()
            repeat(NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS - 1) {
                store.recordNativePushRegistrationSyncAttempt()
            }

            // Simulate token A's 4th attempt (runAttemptCount = 3) queued in backoff under generation A.
            val staleQueued =
                listOf(
                    NativePushSyncWorkSnapshot(
                        state = WorkInfo.State.ENQUEUED,
                        runAttemptCount = NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS - 1,
                        tags = setOf(nativePushRegistrationSyncGenerationTag(genA)),
                    ),
                )
            // Rotate to token B while FGS is rejected: generation advances and attempts reset.
            assertTrue(store.recordRotatedTokenAndPendingSync("token-B"))
            val genB = store.nativePushRegistrationSyncGeneration()
            assertTrue("rotation must advance generation", genB > genA)
            assertEquals(0, store.nativePushRegistrationSyncAttempts())

            var chosenPolicy: ExistingWorkPolicy? = null
            var enqueuedGeneration: Long? = null
            assertTrue(
                NativePushRegistrationSyncScheduler.schedule(
                    store = store,
                    work = { staleQueued },
                    enqueue = { policy, generation ->
                        chosenPolicy = policy
                        enqueuedGeneration = generation
                    },
                ),
            )
            assertEquals(ExistingWorkPolicy.REPLACE, chosenPolicy)
            assertEquals(genB, enqueuedGeneration)

            assertOlderGenerationReplacedAndNewTokenRetries(store, genA, genB)
        }

    private suspend fun assertOlderGenerationReplacedAndNewTokenRetries(
        store: PushTokenStore,
        genA: Long,
        genB: Long,
    ) {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            app,
            Configuration
                .Builder()
                .setExecutor(SynchronousExecutor())
                .build(),
        )
        workManagerInitialized = true
        val manager = WorkManager.getInstance(app)
        manager
            .enqueueUniqueWork(
                NativePushRegistrationSyncScheduler.WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                nativePushRegistrationSyncWorkRequest(generation = genA, initialDelayMs = 60_000L),
            ).result
            .get()
        assertTrue(NativePushRegistrationSyncScheduler.schedule(app))
        val replaced = syncWorkInfos(manager).single { it.state == WorkInfo.State.ENQUEUED }
        assertTrue(nativePushRegistrationSyncGenerationTag(genB) in replaced.tags)
        assertEquals(0, replaced.runAttemptCount)

        val fixture =
            NotificationBootstrapTestFixture(
                context = app,
                accounts = listOf(AccountSummaryFfi("account-a", "id-a", true, false, false, true, false)),
                initialNotificationSettings = NotificationSettingsFfi("account-a", "id-a", true, true),
                emitStartupNotification = false,
                onUpsertPushRegistration = { throw IOException("transient failure for token-B") },
                nativePushFallbackPlatform = RecordingNativePushFallbackPlatform(app),
                pushServerConfigProvider = { PushServerConfig("0".repeat(64), null) },
                nativePushCapabilityResolver = { NativePushCapability.Available },
                fcmTokenReader = { "token-B" },
            )
        try {
            val workerApp = NotificationWorkerTestApplication(app, fixture.appState)
            val worker =
                TestListenableWorkerBuilder<NativePushRegistrationSyncWorker>(workerApp)
                    .setRunAttemptCount(replaced.runAttemptCount)
                    .build()
            assertEquals(Result.retry(), pumpingMainLooper { worker.doWork() })
            assertTrue(store.nativePushRegistrationSyncPending())
            assertEquals(1, store.nativePushRegistrationSyncAttempts())
        } finally {
            fixture.close()
        }
    }

    /** Exhausted queued work is replaced, while passive startup recovery skips an active RUNNING worker. */
    @Test
    fun schedulerReplacesExhaustedBackoffAndSkipsRunningOnPassiveRecovery() {
        val store = PushTokenStore.create(app)
        assertTrue(store.recordRotatedTokenAndPendingSync("fresh-token"))
        val currentTag = nativePushRegistrationSyncGenerationTag(store.nativePushRegistrationSyncGeneration())
        var chosenPolicy: ExistingWorkPolicy? = null
        val exhaustedQueued =
            listOf(
                NativePushSyncWorkSnapshot(
                    WorkInfo.State.ENQUEUED,
                    NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS,
                    setOf(currentTag),
                ),
            )

        assertTrue(
            NativePushRegistrationSyncScheduler.schedule(
                store = store,
                work = { exhaustedQueued },
                enqueue = { policy, _ -> chosenPolicy = policy },
            ),
        )
        assertEquals(ExistingWorkPolicy.REPLACE, chosenPolicy)

        var passiveEnqueues = 0
        val running = listOf(NativePushSyncWorkSnapshot(WorkInfo.State.RUNNING, 0, setOf(currentTag)))
        assertTrue(
            NativePushRegistrationSyncScheduler.schedule(
                store = store,
                work = { running },
                passiveRecovery = true,
                enqueue = { _, _ -> passiveEnqueues++ },
            ),
        )
        assertEquals("passive startup scan must skip RUNNING worker", 0, passiveEnqueues)
    }

    /** Missing notification permission and exhausted durable attempts refuse enqueue until reset by a new rotation. */
    @Test
    fun schedulerRefusesMissingPermissionAndExhaustedBudgetUntilNextRotation() {
        val store = PushTokenStore.create(app)
        assertTrue(store.recordRotatedTokenAndPendingSync("fresh-token"))

        var deniedPermissionEnqueues = 0
        assertFalse(
            NativePushRegistrationSyncScheduler.schedule(
                store = store,
                canPostNotifications = { false },
                work = { emptyList() },
                enqueue = { _, _ -> deniedPermissionEnqueues++ },
            ),
        )
        assertEquals("missing POST_NOTIFICATIONS must not enqueue", 0, deniedPermissionEnqueues)

        repeat(NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS) { store.recordNativePushRegistrationSyncAttempt() }
        var exhaustedBudgetEnqueues = 0
        assertFalse(
            NativePushRegistrationSyncScheduler.schedule(
                store = store,
                work = { emptyList() },
                enqueue = { _, _ -> exhaustedBudgetEnqueues++ },
            ),
        )
        assertEquals("exhausted durable budget must not enqueue", 0, exhaustedBudgetEnqueues)

        assertTrue(store.recordRotatedTokenAndPendingSync("newer-token"))
        assertEquals(0, store.nativePushRegistrationSyncAttempts())
        var freshEnqueues = 0
        assertTrue(
            NativePushRegistrationSyncScheduler.schedule(
                store = store,
                work = { emptyList() },
                enqueue = { _, _ -> freshEnqueues++ },
            ),
        )
        assertEquals(1, freshEnqueues)
    }

    /** Cancellation propagates back to WorkManager rather than converting into retry or success. */
    @Test(expected = CancellationException::class)
    fun cancellationPropagates() =
        runTest {
            val store = PushTokenStore.create(app)
            assertTrue(store.recordRotatedTokenAndPendingSync("cancelled-token"))
            executeNativePushRegistrationSyncWork(
                runAttemptCount = 0,
                loadStore = { store },
                syncRegistration = { throw CancellationException("cancelled") },
            )
            Unit
        }

    /** Fatal VM errors propagate rather than retrying. */
    @Test(expected = AssertionError::class)
    fun fatalErrorPropagates() =
        runTest {
            executeNativePushRegistrationSyncWork(
                runAttemptCount = 0,
                loadStore = { throw AssertionError("fatal") },
                syncRegistration = { },
            )
            Unit
        }

    /** WorkManager scheduling skips idle, coalesces bursts behind RUNNING, and re-runs after completion. */
    @Test
    fun schedulerCoalescesBurstDuringRunningWorkerAndReRunsAfterCompletion() =
        runBlocking {
            val store = PushTokenStore.create(app)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val runs = AtomicInteger(0)
            initTestWorkManagerWithHeldWorker(store, started, release, runs)
            val manager = WorkManager.getInstance(app)

            assertTrue(NativePushRegistrationSyncScheduler.schedule(app))
            assertTrue(syncWorkInfos(manager).isEmpty())

            assertTrue(store.recordRotatedTokenAndPendingSync("burst-token-1"))
            assertTrue(NativePushRegistrationSyncScheduler.schedule(app))
            meetQueuedSyncConstraints(manager)
            withTimeout(5_000L) { started.await() }

            repeat(20) {
                assertTrue(store.recordRotatedTokenAndPendingSync("burst-token-next"))
                assertTrue(NativePushRegistrationSyncScheduler.schedule(app))
            }
            val midInfos = syncWorkInfos(manager)
            assertEquals(1, midInfos.count { it.state == WorkInfo.State.RUNNING })
            assertEquals(1, midInfos.count { it.state == WorkInfo.State.BLOCKED })

            release.complete(Unit)
            awaitSyncWorkState(manager) { infos -> infos.none { it.state == WorkInfo.State.RUNNING } }
            meetQueuedSyncConstraints(manager)
            awaitSyncWorkState(manager) { infos -> infos.all { it.state.isFinished } }
            assertEquals(2, runs.get())
            assertFalse(store.nativePushRegistrationSyncPending())

            assertTrue(store.recordRotatedTokenAndPendingSync("burst-token-after"))
            assertTrue(scheduleSyncDirectly(store, manager))
            meetQueuedSyncConstraints(manager)
            awaitSyncWorkState(manager) { infos -> infos.all { it.state.isFinished } }
            assertEquals(3, runs.get())
            assertFalse(store.nativePushRegistrationSyncPending())
        }

    private fun initTestWorkManagerWithHeldWorker(
        store: PushTokenStore,
        started: CompletableDeferred<Unit>,
        release: CompletableDeferred<Unit>,
        runs: AtomicInteger,
    ) {
        val factory =
            object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters,
                ): ListenableWorker? {
                    if (workerClassName != NativePushRegistrationSyncWorker::class.java.name) return null
                    return object : CoroutineWorker(appContext, workerParameters) {
                        override suspend fun doWork(): Result {
                            if (runs.incrementAndGet() == 1) {
                                started.complete(Unit)
                                release.await()
                            }
                            store.clearPendingNativePushRegistrationSync()
                            return Result.success()
                        }
                    }
                }
            }
        WorkManagerTestInitHelper.initializeTestWorkManager(
            app,
            Configuration
                .Builder()
                .setExecutor(SynchronousExecutor())
                .setWorkerFactory(factory)
                .build(),
        )
        workManagerInitialized = true
    }

    private fun syncWorkInfos(manager: WorkManager): List<WorkInfo> =
        manager
            .getWorkInfosForUniqueWork(NativePushRegistrationSyncScheduler.WORK_NAME)
            .get()

    private fun meetQueuedSyncConstraints(manager: WorkManager) {
        val driver = checkNotNull(WorkManagerTestInitHelper.getTestDriver(app))
        syncWorkInfos(manager)
            .filter { it.state == WorkInfo.State.ENQUEUED }
            .forEach { driver.setAllConstraintsMet(it.id) }
    }

    private suspend fun awaitSyncWorkState(
        manager: WorkManager,
        predicate: (List<WorkInfo>) -> Boolean,
    ) {
        withTimeout(5_000L) {
            while (!predicate(syncWorkInfos(manager))) {
                delay(10L)
            }
        }
    }

    private fun scheduleSyncDirectly(
        store: PushTokenStore,
        manager: WorkManager,
    ): Boolean =
        NativePushRegistrationSyncScheduler.schedule(
            store = store,
            work = {
                syncWorkInfos(manager).map { NativePushSyncWorkSnapshot(it.state, it.runAttemptCount, it.tags) }
            },
            enqueue = { policy, generation ->
                manager
                    .enqueueUniqueWork(
                        NativePushRegistrationSyncScheduler.WORK_NAME,
                        policy,
                        nativePushRegistrationSyncWorkRequest(generation),
                    ).result
                    .get()
            },
        )
}
