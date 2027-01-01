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
 * end-to-end across cold bootstrap, transient failures, older-generation replacement,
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
     * cannot clear the pending marker; it hands over to a request for token B, which upserts B before clearing it.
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

                assertEquals("token-A's work ends, token-B has its own", Result.success(), firstRun.await())
                val tokenBTag = nativePushRegistrationSyncGenerationTag(store.nativePushRegistrationSyncGeneration())
                val waiting = syncWorkInfos(WorkManager.getInstance(app)).filterNot { it.state.isFinished }
                assertTrue(waiting.any { tokenBTag in it.tags })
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
                workManagerInitialized = true
                fixture.close()
            }
        }

    /**
     * Rotating to token B while token A waits out a grown retry interval must replace the older-generation
     * request with a fresh one, so token B starts again from the shortest interval (#5465).
     */
    @Test
    fun rotationDuringBackoffReplacesOlderGenerationAndPreservesRetryForNewToken() =
        runBlocking {
            val store = PushTokenStore.create(app)
            assertTrue(store.recordRotatedTokenAndPendingSync("token-A"))
            val genA = store.nativePushRegistrationSyncGeneration()
            repeat(GROWN_BACKOFF_ATTEMPTS) { store.recordNativePushRegistrationSyncAttempt() }

            // Simulate token A's next attempt queued in a grown backoff under generation A.
            val staleQueued =
                listOf(
                    NativePushSyncWorkSnapshot(
                        state = WorkInfo.State.ENQUEUED,
                        runAttemptCount = GROWN_BACKOFF_ATTEMPTS,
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

    /** Queued work for the current token keeps its growing interval, and passive recovery skips a RUNNING worker. */
    @Test
    fun schedulerKeepsCurrentBackoffAndSkipsRunningOnPassiveRecovery() {
        val store = PushTokenStore.create(app)
        assertTrue(store.recordRotatedTokenAndPendingSync("fresh-token"))
        val currentTag = nativePushRegistrationSyncGenerationTag(store.nativePushRegistrationSyncGeneration())
        var enqueues = 0
        val waiting =
            listOf(NativePushSyncWorkSnapshot(WorkInfo.State.ENQUEUED, GROWN_BACKOFF_ATTEMPTS, setOf(currentTag)))

        assertTrue(
            NativePushRegistrationSyncScheduler.schedule(
                store = store,
                work = { waiting },
                enqueue = { _, _ -> enqueues++ },
            ),
        )
        assertEquals("a restarted interval would never grow to its maximum", 0, enqueues)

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

    /** A missing notification permission refuses enqueue, and earlier failed attempts never do. */
    @Test
    fun schedulerRefusesOnlyMissingPermission() {
        val store = PushTokenStore.create(app)
        assertTrue(store.recordRotatedTokenAndPendingSync("fresh-token"))
        repeat(GROWN_BACKOFF_ATTEMPTS) { store.recordNativePushRegistrationSyncAttempt() }
        var enqueues = 0
        val schedule = { allowed: Boolean ->
            NativePushRegistrationSyncScheduler.schedule(
                store = store,
                canPostNotifications = { allowed },
                work = { emptyList() },
                enqueue = { _, _ -> enqueues++ },
            )
        }

        assertFalse(schedule(false))
        assertEquals("missing POST_NOTIFICATIONS must not enqueue", 0, enqueues)
        assertTrue(schedule(true))
        assertEquals(1, enqueues)
    }

    /** A new token never waits behind an old token's retry interval (#6353). */
    @Test
    fun schedulerReplacesASuccessorHeldUpByAnOldRetry() {
        val store = PushTokenStore.create(app)
        assertTrue(store.recordRotatedTokenAndPendingSync("token-A"))
        val oldTag = nativePushRegistrationSyncGenerationTag(store.nativePushRegistrationSyncGeneration())
        assertTrue(store.recordRotatedTokenAndPendingSync("token-B"))
        val newTag = nativePushRegistrationSyncGenerationTag(store.nativePushRegistrationSyncGeneration())
        val chosen = mutableListOf<ExistingWorkPolicy>()

        assertTrue(
            NativePushRegistrationSyncScheduler.schedule(
                store = store,
                work = {
                    listOf(
                        NativePushSyncWorkSnapshot(WorkInfo.State.ENQUEUED, GROWN_BACKOFF_ATTEMPTS, setOf(oldTag)),
                        NativePushSyncWorkSnapshot(WorkInfo.State.BLOCKED, 0, setOf(newTag)),
                    )
                },
                enqueue = { policy, _ -> chosen += policy },
            ),
        )
        assertEquals(listOf(ExistingWorkPolicy.REPLACE), chosen)
    }

    /** A slowed-down retry that outlives the sync it was for never holds back the next one (#6353). */
    @Test
    fun schedulerReplacesARetryLeftByAFinishedSync() {
        val store = PushTokenStore.create(app)
        val finishes =
            listOf<() -> Unit>(
                { assertTrue(store.completeRegistrationSyncIfCurrent { true }) },
                { store.clearPendingNativePushRegistrationSync() },
            )
        finishes.forEach { finish ->
            assertTrue(store.recordRotatedTokenAndPendingSync("token-A"))
            val oldTag = nativePushRegistrationSyncGenerationTag(store.nativePushRegistrationSyncGeneration())
            val leftover = NativePushSyncWorkSnapshot(WorkInfo.State.ENQUEUED, GROWN_BACKOFF_ATTEMPTS, setOf(oldTag))
            finish()
            store.recordPendingNativePushRegistrationSync()
            val chosen = mutableListOf<ExistingWorkPolicy>()

            assertTrue(
                NativePushRegistrationSyncScheduler.schedule(
                    store = store,
                    work = { listOf(leftover) },
                    enqueue = { policy, _ -> chosen += policy },
                ),
            )
            assertEquals(listOf(ExistingWorkPolicy.REPLACE), chosen)
        }
    }

    /** Cancellation propagates back to WorkManager rather than converting into retry or success. */
    @Test(expected = CancellationException::class)
    fun cancellationPropagates() =
        runTest {
            val store = PushTokenStore.create(app)
            assertTrue(store.recordRotatedTokenAndPendingSync("cancelled-token"))
            executeNativePushRegistrationSyncWork(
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

    private companion object {
        const val GROWN_BACKOFF_ATTEMPTS = 9
    }
}
