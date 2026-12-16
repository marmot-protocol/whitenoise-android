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

/**
 * Verifies [NativePushRegistrationSyncWorker] and [NativePushRegistrationSyncScheduler]
 * end-to-end across cold bootstrap, transient failures, retry bounds, and WorkManager bursts.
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

    /** A cold worker bootstraps the runtime, upserts the rotated token, and clears the durable marker. */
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
                store.setToken("cold-worker-rotated-token")
                store.recordPendingNativePushRegistrationSync()
                assertNull(fixture.appState.notificationDelivery.marmotRuntime)

                val workerApp = NotificationWorkerTestApplication(app, fixture.appState)
                val worker = TestListenableWorkerBuilder<NativePushRegistrationSyncWorker>(workerApp).build()

                val result = pumpingMainLooper { worker.doWork() }

                assertEquals(Result.success(), result)
                assertTrue("cold-worker-rotated-token" in fixture.upsertedPushTokens)
                assertFalse(store.nativePushRegistrationSyncPending())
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
                store.setToken("retry-rotated-token")
                store.recordPendingNativePushRegistrationSync()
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

                shouldFail.set(false)
                val secondWorker =
                    TestListenableWorkerBuilder<NativePushRegistrationSyncWorker>(workerApp)
                        .setRunAttemptCount(1)
                        .build()
                val secondResult = pumpingMainLooper { secondWorker.doWork() }
                assertEquals(Result.success(), secondResult)
                assertTrue("retry-rotated-token" in fixture.upsertedPushTokens)
                assertFalse(store.nativePushRegistrationSyncPending())
            } finally {
                fixture.close()
            }
        }

    /** Exhausted retries return Result.success() (never failure) while keeping the durable marker. */
    @Test
    fun exhaustedAttemptsPreservePendingMarkerWithoutFailingChain() =
        runTest {
            val store = PushTokenStore.create(app)
            store.recordPendingNativePushRegistrationSync()
            repeat(NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS) { attempt ->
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
                    runAttemptCount = NATIVE_PUSH_REGISTRATION_SYNC_MAX_ATTEMPTS,
                    loadStore = { error("exhausted worker must not reopen store") },
                    syncRegistration = { error("exhausted worker must not sync") },
                ),
            )
            assertTrue(store.nativePushRegistrationSyncPending())
        }

    /** Cancellation propagates back to WorkManager rather than converting into retry or success. */
    @Test(expected = CancellationException::class)
    fun cancellationPropagates() =
        runTest {
            val store = PushTokenStore.create(app)
            store.recordPendingNativePushRegistrationSync()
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

            store.recordPendingNativePushRegistrationSync()
            assertTrue(NativePushRegistrationSyncScheduler.schedule(app))
            meetQueuedSyncConstraints(manager)
            withTimeout(5_000L) { started.await() }

            repeat(20) {
                store.recordPendingNativePushRegistrationSync()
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

            store.recordPendingNativePushRegistrationSync()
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
            states = { syncWorkInfos(manager).map { it.state } },
            enqueue = {
                manager
                    .enqueueUniqueWork(
                        NativePushRegistrationSyncScheduler.WORK_NAME,
                        ExistingWorkPolicy.APPEND_OR_REPLACE,
                        nativePushRegistrationSyncWorkRequest(),
                    ).result
                    .get()
            },
        )
}
