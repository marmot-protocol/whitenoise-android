package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.ListenableWorker.Result
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

private typealias SweepOverride = PerformDisappearingMessageSweep

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTestApplication::class)
class DisappearingMessageSweepWorkerTest {
    private lateinit var application: WhiteNoiseApplication
    private lateinit var appContext: Context

    /** Installs a test WorkManager without constructing the app's native runtime. */
    @Before
    fun setUp() {
        application = ApplicationProvider.getApplicationContext()
        appContext = application.applicationContext
        WorkManagerTestInitHelper.initializeTestWorkManager(
            application,
            Configuration
                .Builder()
                .setExecutor(SynchronousExecutor())
                .setWorkerFactory(sweepWorkerFactory(sweepOverride = {}, inventory = { emptyList() }))
                .build(),
        )
    }

    /**
     * The account owner's own publication reaches the schedule with no Activity and no Compose runtime: an unknown
     * inventory keeps persisted work, a background unlink cancels it, a failed read keeps it cancelled, and sign-in
     * re-arms it.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun backgroundUnlinkCancelsPersistedWorkAndSignInRearmsIt() =
        runTest {
            val manager = WorkManager.getInstance(appContext)

            fun activeWork() =
                manager
                    .getWorkInfosForUniqueWork("disappearing_message_sweep")
                    .get()
                    .filterNot { work -> work.state.isFinished }
            DisappearingMessageSweepWorker.reconcileSchedule(appContext, hasEligibleAccount = true).result.get()
            val previous = activeWork().single()
            val state = unreadInventoryAppState()
            backgroundScope.launch {
                DisappearingMessageSweepWorker.observeAccountInventory(
                    appContext,
                    state.authoritativeAccounts,
                )
            }
            runCurrent()
            assertEquals(previous.id, activeWork().single().id)

            // MarmotKit persists signed-out and unlinked together before publishing the inventory.
            val unlinked = account(signedOut = true).copy(unlinked = true)
            state.publishRefreshedAccountList(kotlin.Result.success(listOf(unlinked)))
            runCurrent()
            assertEquals(emptyList<WorkInfo>(), activeWork())
            assertEquals(WorkInfo.State.CANCELLED, manager.getWorkInfoById(previous.id).get()?.state)

            state.publishRefreshedAccountList(kotlin.Result.failure(IllegalStateException("account read unavailable")))
            runCurrent()
            assertEquals(emptyList<WorkInfo>(), activeWork())

            state.publishRefreshedAccountList(kotlin.Result.success(listOf(account())))
            runCurrent()
            assertNotEquals(previous.id, activeWork().single().id)
        }

    /** Applies low-battery deferral to the persisted job while keeping its scheduled identity. */
    @Test
    fun existingSweepGetsTheBatteryConstraint() {
        val manager = WorkManager.getInstance(appContext)
        val previous = PeriodicWorkRequestBuilder<DisappearingMessageSweepWorker>(1, TimeUnit.HOURS).build()
        manager
            .enqueueUniquePeriodicWork("disappearing_message_sweep", ExistingPeriodicWorkPolicy.KEEP, previous)
            .result
            .get()

        DisappearingMessageSweepWorker.reconcileSchedule(appContext, hasEligibleAccount = true).result.get()

        val updated = manager.getWorkInfosForUniqueWork("disappearing_message_sweep").get().single()
        assertEquals(previous.id, updated.id)
        assertTrue(updated.constraints.requiresBatteryNotLow())
    }

    /** A failed read after a signed-in inventory is unknown, so it must not cancel the armed job. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun failedAccountReadKeepsTheArmedJob() =
        runTest {
            val manager = WorkManager.getInstance(appContext)
            val state = unreadInventoryAppState()
            backgroundScope.launch {
                DisappearingMessageSweepWorker.observeAccountInventory(
                    appContext,
                    state.authoritativeAccounts,
                )
            }
            state.publishRefreshedAccountList(kotlin.Result.success(listOf(account())))
            runCurrent()
            val armed = manager.getWorkInfosForUniqueWork("disappearing_message_sweep").get().single()

            state.publishRefreshedAccountList(kotlin.Result.failure(IllegalStateException("account read unavailable")))
            runCurrent()

            val current = manager.getWorkInfosForUniqueWork("disappearing_message_sweep").get().single()
            assertEquals(armed.id, current.id)
            assertEquals(WorkInfo.State.ENQUEUED, current.state)
        }

    /** A completed eligible sweep settles the WorkManager attempt successfully. */
    @Test
    fun doWorkSucceedsWhenSweepCompletes() =
        runTest {
            val worker = buildWorkerWithSweepOverride(sweepOverride = { })

            assertEquals(Result.success(), worker.doWork())
        }

    /** An empty cold inventory never creates AppState or calls the sweep. */
    @Test
    fun emptyColdProcessSkipsRuntimeAndSweep() =
        runTest {
            var sweepCalls = 0
            val worker =
                buildWorkerWithSweepOverride(
                    sweepOverride = { sweepCalls++ },
                    inventory = { emptyList() },
                )

            assertNull(application.initializedAppState())
            assertEquals(Result.success(), worker.doWork())
            assertEquals(0, sweepCalls)
            assertNull(application.initializedAppState())
        }

    /** Signed-out and non-signing identities cannot admit background retention work. */
    @Test
    fun signedOutAndNonSigningAccountsSkipSweep() =
        runTest {
            var sweepCalls = 0
            val worker =
                buildWorkerWithSweepOverride(
                    sweepOverride = { sweepCalls++ },
                    inventory = {
                        listOf(account(signedOut = true), account(label = "read-only", localSigning = false))
                    },
                )

            assertEquals(Result.success(), worker.doWork())
            assertEquals(0, sweepCalls)
        }

    /** An eligible inventory in a cold process admits the sweep only after the account read. */
    @Test
    fun eligibleColdProcessRunsSweepAfterAuthoritativePreflight() =
        runTest {
            val calls = mutableListOf<String>()
            val worker =
                buildWorkerWithSweepOverride(
                    sweepOverride = {
                        assertEquals(listOf("inventory"), calls)
                        calls += "sweep"
                    },
                    inventory = {
                        assertNull(application.initializedAppState())
                        calls += "inventory"
                        listOf(account(localSigning = false, externalSigning = true))
                    },
                )

            assertNull(application.initializedAppState())
            assertEquals(Result.success(), worker.doWork())
            assertEquals(listOf("inventory", "sweep"), calls)
        }

    /** An unknown inventory retries rather than treating account eligibility as false. */
    @Test
    fun uncertainEligibilityRetriesWithoutStartingSweep() =
        runTest {
            var sweepCalls = 0
            val worker =
                buildWorkerWithSweepOverride(
                    sweepOverride = { sweepCalls++ },
                    inventory = { throw IOException("account store unavailable") },
                )

            assertEquals(Result.retry(), worker.doWork())
            assertEquals(0, sweepCalls)
        }

    /** A sweep failure asks WorkManager for its ordinary backoff retry. */
    @Test
    fun doWorkRetriesTransientSweepFailures() =
        runTest {
            val worker =
                buildWorkerWithSweepOverride(
                    sweepOverride = {
                        throw IOException("offline")
                    },
                )

            assertEquals(Result.retry(), worker.doWork())
        }

    /** Cancellation remains visible to WorkManager instead of becoming a retry result. */
    @Test
    fun doWorkRethrowsCancellation() =
        runTest {
            val worker =
                buildWorkerWithSweepOverride(
                    sweepOverride = {
                        throw CancellationException("cancelled")
                    },
                )

            try {
                worker.doWork()
                error("expected cancellation")
            } catch (_: CancellationException) {
                // expected
            }
        }

    /** A context outside the app's runtime domain has no retention work to run. */
    @Test
    fun doWorkSucceedsWhenApplicationIsNotWhiteNoiseApplication() =
        runTest {
            val wrapped = NonWhiteNoiseApplicationContext(appContext)
            val worker =
                TestListenableWorkerBuilder
                    .from<DisappearingMessageSweepWorker>(wrapped, DisappearingMessageSweepWorker::class.java)
                    .build()

            assertEquals(Result.success(), worker.doWork())
        }

    /** Builds the real account owner with an unread inventory, as a background process holds before its first read. */
    private fun unreadInventoryAppState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = application,
            draftStore = DraftStore.forContext(application),
            accountIdHexResolver = { null },
            accounts = emptyList(),
            activeAccountRef = null,
        )

    /** Builds native-shaped inventory rows with independently controlled signing and sign-out flags. */
    private fun account(
        label: String = "alice",
        localSigning: Boolean = true,
        externalSigning: Boolean = false,
        signedOut: Boolean = false,
    ): AccountSummaryFfi =
        AccountSummaryFfi(
            label = label,
            accountIdHex = "hex-$label",
            localSigning = localSigning,
            externalSigning = externalSigning,
            signedOut = signedOut,
            running = !signedOut,
            unlinked = false,
        )

    /** Injects account and sweep seams while preserving the worker's real WorkManager entry point. */
    private fun buildWorkerWithSweepOverride(
        sweepOverride: SweepOverride,
        inventory: () -> List<AccountSummaryFfi> = { listOf(account()) },
    ): DisappearingMessageSweepWorker =
        TestListenableWorkerBuilder
            .from<DisappearingMessageSweepWorker>(appContext, DisappearingMessageSweepWorker::class.java)
            .setWorkerFactory(sweepWorkerFactory(sweepOverride, inventory))
            .build()

    /** Restricts test overrides to this worker so other WorkManager workers keep their factory. */
    private fun sweepWorkerFactory(
        sweepOverride: SweepOverride,
        inventory: () -> List<AccountSummaryFfi>,
    ): WorkerFactory =
        object : WorkerFactory() {
            /** Builds only the requested sweep worker with its injected preflight and sweep seams. */
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters,
            ): ListenableWorker? {
                if (workerClassName != DisappearingMessageSweepWorker::class.java.name) return null
                val runtime =
                    BackgroundAccountWorkerRuntime(existingRuntime = { null }, openRuntime = {
                        borrowedRuntimeFixture(inventory)
                    })
                return DisappearingMessageSweepWorker(appContext, workerParameters, sweepOverride, runtime)
            }
        }

    private class NonWhiteNoiseApplicationContext(
        base: Context,
    ) : ContextWrapper(base) {
        /** Exposes a foreign application context to exercise the worker's guarded cast. */
        override fun getApplicationContext(): Context = this
    }
}
