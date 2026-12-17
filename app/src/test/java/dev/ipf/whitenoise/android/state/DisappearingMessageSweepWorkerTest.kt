package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.Constraints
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
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
@OptIn(ExperimentalCoroutinesApi::class)
class DisappearingMessageSweepWorkerTest {
    private val revisions = kotlinx.coroutines.flow.MutableStateFlow(0L)
    private val nowMillis = System.currentTimeMillis()
    private val newDeadline = nowMillis + TimeUnit.HOURS.toMillis(3)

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
    @Test
    fun backgroundUnlinkCancelsPersistedWorkAndSignInRearmsIt() =
        runTest {
            val manager = WorkManager.getInstance(appContext)

            fun activeWork() =
                manager
                    .getWorkInfosForUniqueWork("disappearing_message_sweep")
                    .get()
                    .filterNot { work -> work.state.isFinished }
            RetentionWakeSchedule(appContext).applyDeadline(newDeadline, nowMillis)
            val previous = activeWork().single()
            val state = unreadInventoryAppState()
            backgroundScope.launch {
                RetentionWakeSchedule(appContext).observe(state.authoritativeAccounts, revisions) { newDeadline }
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

    /** Retires the old periodic job and removes any battery constraint. */
    @Test
    fun reconcileClearsBatteryConstraintFromExistingSweep() =
        runTest {
            val manager = WorkManager.getInstance(appContext)
            val previous =
                PeriodicWorkRequestBuilder<DisappearingMessageSweepWorker>(1, TimeUnit.HOURS)
                    .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                    .build()
            manager
                .enqueueUniquePeriodicWork("disappearing_message_sweep", ExistingPeriodicWorkPolicy.KEEP, previous)
                .result
                .get()

            RetentionWakeSchedule(appContext).applyDeadline(newDeadline, nowMillis)

            val updated =
                manager.getWorkInfosForUniqueWork("disappearing_message_sweep").get().single { !it.state.isFinished }
            assertNotEquals(previous.id, updated.id)
            assertNull(updated.periodicityInfo)
            assertFalse(updated.constraints.requiresBatteryNotLow())
        }

    /** A failed read after a signed-in inventory is unknown, so it must not cancel the armed job. */
    @Test
    fun failedAccountReadKeepsTheArmedJob() =
        runTest {
            val manager = WorkManager.getInstance(appContext)
            val state = unreadInventoryAppState()
            backgroundScope.launch {
                RetentionWakeSchedule(appContext).observe(state.authoritativeAccounts, revisions) { newDeadline }
            }
            state.publishRefreshedAccountList(kotlin.Result.success(listOf(account())))
            runCurrent()
            val armed = manager.getWorkInfosForUniqueWork("disappearing_message_sweep").get().single()
            state.publishRefreshedAccountList(kotlin.Result.failure(IllegalStateException("account read unavailable")))
            runCurrent()
            val current = manager.getWorkInfosForUniqueWork("disappearing_message_sweep").get().single()
            assertEquals(armed.id, current.id)
            assertTrue(
                "expected armed periodic work, was ${current.state}",
                current.state == WorkInfo.State.ENQUEUED || current.state == WorkInfo.State.RUNNING,
            )
        }

    /** A received message arms the first deadline without changing accounts. A later read can remove it. */
    @Test
    fun noExpiryStaysAsleepUntilAnEventAddsADeadline() =
        runTest {
            val state = unreadInventoryAppState()
            var due: Long? = null
            val manager = WorkManager.getInstance(appContext)

            fun pending() =
                manager.getWorkInfosForUniqueWork("disappearing_message_sweep").get().filterNot {
                    it.state.isFinished
                }
            backgroundScope.launch {
                RetentionWakeSchedule(appContext).observe(state.authoritativeAccounts, revisions) { due }
            }
            state.publishRefreshedAccountList(kotlin.Result.success(listOf(account())))
            runCurrent()
            assertEquals(emptyList<WorkInfo>(), pending())
            due = newDeadline
            revisions.value++
            advanceTimeBy(TimeUnit.SECONDS.toMillis(3))
            runCurrent()
            val wake = pending().single()
            assertNull(wake.periodicityInfo)
            assertEquals(newDeadline.toDouble(), wake.nextScheduleTimeMillis.toDouble(), 5_000.0)
            due = null
            revisions.value++
            advanceTimeBy(TimeUnit.SECONDS.toMillis(3))
            runCurrent()
            assertEquals(emptyList<WorkInfo>(), pending())
        }

    /** An unavailable account cannot mask an earlier expiry on another signing account. */
    @Test
    fun earliestKnownExpiryWinsAndFailedReadsAreRetried() =
        runTest {
            val accounts = listOf(account(label = "one"), account(label = "two"), account(localSigning = false))
            val deadline =
                earliestRetentionDeadline(accounts, nowMillis) { label ->
                    if (label == "two") throw IOException()
                    nowMillis + 7_000L
                }
            assertEquals(nowMillis + 7_000L, deadline)
            assertEquals(
                nowMillis + TimeUnit.MINUTES.toMillis(15),
                earliestRetentionDeadline(accounts, nowMillis) {
                    throw IOException()
                },
            )
            assertNull(earliestRetentionDeadline(accounts, nowMillis) { null })
        }

    /** Repeated notifications cannot move an already-due wake another minute into the future. */
    @Test
    fun advancingNativeNowDoesNotStarveAClosedChat() =
        runTest {
            val schedule = RetentionWakeSchedule(appContext)
            val manager = WorkManager.getInstance(appContext)

            fun active(): WorkInfo {
                val work = manager.getWorkInfosForUniqueWork("disappearing_message_sweep").get()
                return work.single { !it.state.isFinished }
            }

            schedule.applyDeadline(nowMillis, nowMillis)
            val first = active()
            val later = nowMillis + TimeUnit.SECONDS.toMillis(30)
            schedule.applyDeadline(later, later)
            assertEquals(first.id, active().id)
            schedule.pruneFailed("other", nowMillis)
            schedule.pruneFailed("other", later)
            assertEquals(nowMillis + TimeUnit.MINUTES.toMillis(15), schedule.boundedDeadline("other", later))
            assertEquals(later, schedule.boundedDeadline("healthy", later))
        }

    /** Saturating native deadlines still produce an admissible WorkManager delay. */
    @Test
    fun veryDistantDeadlineArmsBoundedRecheck() =
        runTest {
            RetentionWakeSchedule(appContext).applyDeadline(Long.MAX_VALUE, nowMillis)
            val manager = WorkManager.getInstance(appContext)
            val pending = manager.getWorkInfosForUniqueWork("disappearing_message_sweep").get()
            assertTrue(pending.single().nextScheduleTimeMillis < Long.MAX_VALUE)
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
            val worker = buildWorkerWithSweepOverride({ sweepCalls++ }, { emptyList() })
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
                buildWorkerWithSweepOverride({ sweepCalls++ }, { throw IOException("account store unavailable") })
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

    /** An ineligible account with an overdue expiry backs off to the retry gap instead of spinning every minute. */
    @Test
    fun earliestRetentionDeadlineBacksOffOverdueIneligibleAccountsAndSkipsAbsentOnes() =
        runTest {
            val overdue = nowMillis - TimeUnit.MINUTES.toMillis(5)
            val expectedBackoff = nowMillis + TimeUnit.MINUTES.toMillis(15)
            val backedOff =
                earliestRetentionDeadline(
                    accounts = listOf(account("pending")),
                    now = nowMillis,
                    eligible = { false },
                ) { overdue }
            assertEquals(expectedBackoff, backedOff)

            val absent =
                earliestRetentionDeadline(
                    accounts = listOf(account("pending")),
                    now = nowMillis,
                    eligible = { false },
                ) { null }
            assertNull(absent)

            val unreadable =
                earliestRetentionDeadline(
                    accounts = listOf(account("pending")),
                    now = nowMillis,
                    eligible = { false },
                ) { throw IOException("not ready") }
            assertEquals(expectedBackoff, unreadable)

            val mixed =
                earliestRetentionDeadline(
                    accounts = listOf(account("pending"), account("ready")),
                    now = nowMillis,
                    eligible = { it.label == "ready" },
                ) { overdue }
            assertEquals(overdue, mixed)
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
        StateRecords.accountSummary(
            label = label,
            accountIdHex = "hex-$label",
            localSigning = localSigning,
            externalSigning = externalSigning,
            signedOut = signedOut,
            running = !signedOut,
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
