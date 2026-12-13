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

/** Pins [reconcilePeriodicWork] enqueue, keep and cancel behavior against a test WorkManager. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MediaDecodeTestApplication::class)
class PeriodicWorkScheduleReconcilerTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val workManager: WorkManager get() = WorkManager.getInstance(context)

    /** Worker body that is never executed; only the schedule is inspected. */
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
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
    }

    /** Builds a periodic request whose initial delay keeps it from running during the test. */
    private fun request(): PeriodicWorkRequest =
        PeriodicWorkRequestBuilder<NoopWorker>(1, TimeUnit.DAYS)
            .setInitialDelay(1, TimeUnit.DAYS)
            .build()

    /** Lists the unfinished work registered under [NAME]. */
    private fun activeWork(): List<WorkInfo> {
        val infos = workManager.getWorkInfosForUniqueWork(NAME).get()
        return infos.filterNot { it.state.isFinished }
    }

    /** Runs the reconciler and waits for the returned operation. */
    private fun reconcile(
        eligible: Boolean,
        policy: ExistingPeriodicWorkPolicy = ExistingPeriodicWorkPolicy.KEEP,
        build: () -> PeriodicWorkRequest = ::request,
    ) = reconcilePeriodicWork(context, NAME, eligible, policy, build).result.get()

    /** Eligibility enqueues the built request under the unique name. */
    @Test
    fun eligibleEnqueuesBuiltRequest() {
        val built = request()

        reconcile(eligible = true) { built }

        assertEquals(built.id, activeWork().single().id)
    }

    /** With KEEP, a repeat reconcile retains the existing work instead of replacing it. */
    @Test
    fun eligibleWithKeepRetainsExistingWork() {
        val first = request()
        reconcile(eligible = true) { first }

        reconcile(eligible = true) { request() }

        assertEquals(first.id, activeWork().single().id)
    }

    /** Ineligibility cancels the unique work and never builds a request. */
    @Test
    fun ineligibleCancelsWorkWithoutBuildingRequest() {
        val first = request()
        reconcile(eligible = true) { first }

        reconcile(eligible = false) { throw AssertionError("no request may be built while ineligible") }

        assertTrue(activeWork().isEmpty())
        assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(first.id).get()?.state)
    }

    private companion object {
        const val NAME = "periodic_work_reconciler_test"
    }
}
