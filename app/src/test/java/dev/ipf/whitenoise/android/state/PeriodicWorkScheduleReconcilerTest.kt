package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerExceptionInfo
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTestApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/** Pins how the app retires the history backup job that earlier versions scheduled (#6247). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MediaDecodeTestApplication::class)
class PeriodicWorkScheduleReconcilerTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val workManager: WorkManager get() = WorkManager.getInstance(context)
    private val loadFailures = mutableListOf<WorkerExceptionInfo>()

    /** Stands in for the removed worker when a request is built; its body never runs. */
    class NoopWorker(
        appContext: Context,
        params: WorkerParameters,
    ) : CoroutineWorker(appContext, params) {
        /** Succeeds immediately. */
        override suspend fun doWork(): Result = Result.success()
    }

    /** Installs an isolated scheduler without opening native account state. */
    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration
                .Builder()
                .setExecutor(SynchronousExecutor())
                .setWorkerInitializationExceptionHandler { loadFailures += it }
                .build(),
        )
    }

    /** Stores the job an earlier version left behind, naming a worker class this version no longer has. */
    private fun seedRetiredWork(): PeriodicWorkRequest {
        val request =
            PeriodicWorkRequestBuilder<NoopWorker>(1, TimeUnit.DAYS).setInitialDelay(1, TimeUnit.DAYS).build()
        request.workSpec.workerClassName = REMOVED_WORKER
        workManager
            .enqueueUniquePeriodicWork("history_backup", ExistingPeriodicWorkPolicy.KEEP, request)
            .result
            .get()
        assertEquals(WorkInfo.State.ENQUEUED, stateOf(request))
        return request
    }

    /** Reads the stored state of [request]. */
    private fun stateOf(request: PeriodicWorkRequest) = workManager.getWorkInfoById(request.id).get()?.state

    /** The job left by an earlier version is cancelled under its original unique name. */
    @Test
    fun retiredHistoryBackupWorkIsCancelled() {
        val request = seedRetiredWork()

        cancelRetiredPeriodicWork(context).result.get()

        assertEquals(WorkInfo.State.CANCELLED, stateOf(request))
    }

    /** An install that never scheduled the job completes the same step without storing anything. */
    @Test
    fun cancellingWithoutRetiredWorkIsANoOp() {
        cancelRetiredPeriodicWork(context).result.get()

        assertEquals(0, workManager.getWorkInfosForUniqueWork("history_backup").get().size)
    }

    /** A job that comes due first cannot load its worker, stays queued without crashing and is then cancelled. */
    @Test
    fun retiredWorkDueBeforeTheCancelDoesNotCrash() {
        val request = seedRetiredWork()

        checkNotNull(WorkManagerTestInitHelper.getTestDriver(context)).setInitialDelayMet(request.id)

        assertEquals(REMOVED_WORKER, loadFailures.single().workerClassName)
        assertTrue(loadFailures.single().throwable is ClassNotFoundException)
        assertEquals(WorkInfo.State.ENQUEUED, stateOf(request))
        cancelRetiredPeriodicWork(context).result.get()
        assertEquals(WorkInfo.State.CANCELLED, stateOf(request))
    }

    private companion object {
        const val REMOVED_WORKER = "dev.ipf.whitenoise.android.state.HistoryBackupWorker"
    }
}
