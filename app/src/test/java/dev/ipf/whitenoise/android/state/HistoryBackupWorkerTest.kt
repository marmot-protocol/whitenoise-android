package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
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
import dev.ipf.marmotkit.BackgroundBackupOutcomeFfi
import dev.ipf.marmotkit.BackupSettingsFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTestApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED

/** Verifies [HistoryBackupWorker] self-cancellation, preflight boundaries, and per-account backup execution. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = MediaDecodeTestApplication::class)
class HistoryBackupWorkerTest {
    private lateinit var application: WhiteNoiseApplication
    private lateinit var appContext: Context
    private val workManager: WorkManager get() = WorkManager.getInstance(appContext)

    /** Installs an isolated WorkManager without booting native storage. */
    @Before
    fun setUp() {
        application = ApplicationProvider.getApplicationContext()
        appContext = application.applicationContext
        WorkManagerTestInitHelper.initializeTestWorkManager(
            application,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
    }

    /** A signed-out cold inventory never constructs AppState, skips visits, and cancels stale periodic work. */
    @Test
    fun signedOutColdInventoryCancelsStalePeriodicWorkWithoutConstructingAppState() =
        runBlocking {
            HistoryBackupWorker.reconcileSchedule(appContext, eligible = true).result.get()
            val previous = activeWork().single()
            var visitCalls = 0
            val fake = FakeBackupMarmot(accounts = listOf(account("alice", signedOut = true)))
            val worker =
                buildWorker(
                    fake = fake,
                    visitOverride = {
                        visitCalls += 1
                        HistoryBackupVisitOutcome.Settled
                    },
                )

            assertNull(application.initializedAppState())
            assertEquals(Result.success(), worker.doWork())
            assertNull("signed-out cold preflight must not construct AppState", application.initializedAppState())
            assertEquals(0, visitCalls)
            assertEquals(1, fake.opens)
            assertEquals(1, fake.closes)
            assertTrue(activeWork().isEmpty())
            assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(previous.id).get()?.state)
        }

    /** When all accounts have backups off, the worker self-cancels stale periodic work. */
    @Test
    fun notNeededVisitSelfCancelsStalePeriodicWork() =
        runBlocking {
            HistoryBackupWorker.reconcileSchedule(appContext, eligible = true).result.get()
            val previous = activeWork().single()
            val fake = FakeBackupMarmot(accounts = listOf(account("alice")))
            val worker = buildWorker(fake = fake, visitOverride = { HistoryBackupVisitOutcome.NotNeeded() })

            assertEquals(Result.success(), worker.doWork())
            assertTrue(activeWork().isEmpty())
            assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(previous.id).get()?.state)
        }

    /** A cold visit where runtime attachment advances schedule revisions with no activity still cancels stale work. */
    @Test
    fun coldVisitWithRuntimeAttachmentAndNoActivityCancelsStaleWork() =
        runBlocking {
            HistoryBackupWorker.reconcileSchedule(appContext, eligible = true).result.get()
            val previous = activeWork().single()
            assertFalse(application.isHistoryBackupSchedulingReleased)
            val revisionBefore = HistoryBackupScheduleSignals.revisions.value
            val fake =
                FakeBackupMarmot(
                    accounts = listOf(account("alice")),
                    enabledByAccount = mapOf("alice" to false),
                )
            val worker =
                buildWorker(
                    fake = fake,
                    visitOverride = {
                        HistoryBackupConditions.attach(appContext, fake.marmot) {
                            HistoryBackupFacts(wifi = true, charging = true)
                        }
                        runDueHistoryBackupsForRuntime(
                            marmot = fake.marmot,
                            accounts = fake.accounts,
                            setupEligibility = { true },
                            budgetMillis = 60_000L,
                            reportConditions = { true },
                            ioDispatcher = Dispatchers.Unconfined,
                        )
                    },
                )
            try {
                assertEquals(Result.success(), worker.doWork())
                assertTrue(
                    "runtime attachment must advance the schedule revision",
                    HistoryBackupScheduleSignals.revisions.value > revisionBefore,
                )
                assertTrue("cold visit with backups off must retire stale work", activeWork().isEmpty())
                assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(previous.id).get()?.state)
            } finally {
                HistoryBackupConditions.detach(fake.marmot)
            }
        }

    /** An invalidation mid-check triggers a recheck before retiring or preserving the schedule. */
    @Test
    fun invalidationDuringEligibilityCheckRechecksBeforeRetiringOrKeepingSchedule() =
        runBlocking {
            HistoryBackupWorker.reconcileSchedule(appContext, eligible = true).result.get()
            val scheduled = activeWork().single()
            val fake = FakeBackupMarmot(accounts = listOf(account("alice")))

            var enableAttempts = 0
            val enabledWorker =
                buildWorker(
                    fake = fake,
                    visitOverride = {
                        enableAttempts += 1
                        val observed = HistoryBackupScheduleSignals.revisions.value
                        if (enableAttempts == 1) {
                            HistoryBackupScheduleSignals.invalidate()
                            HistoryBackupVisitOutcome.NotNeeded(observed)
                        } else {
                            HistoryBackupVisitOutcome.Settled
                        }
                    },
                )
            assertEquals(Result.success(), enabledWorker.doWork())
            assertEquals(2, enableAttempts)
            assertEquals(scheduled.id, activeWork().single().id)

            var benignAttempts = 0
            val benignWorker =
                buildWorker(
                    fake = fake,
                    visitOverride = {
                        benignAttempts += 1
                        val observed = HistoryBackupScheduleSignals.revisions.value
                        if (benignAttempts == 1) HistoryBackupScheduleSignals.invalidate()
                        HistoryBackupVisitOutcome.NotNeeded(observed)
                    },
                )
            assertEquals(Result.success(), benignWorker.doWork())
            assertEquals(2, benignAttempts)
            assertTrue("benign invalidation must still retire stale work on recheck", activeWork().isEmpty())
            assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(scheduled.id).get()?.state)
        }

    /** Settled visits succeed and keep the periodic schedule; unsettled or failing visits retry. */
    @Test
    fun settledVisitSucceedsAndRetryOrFailureRetries() =
        runBlocking {
            HistoryBackupWorker.reconcileSchedule(appContext, eligible = true).result.get()
            val scheduled = activeWork().single()
            val fake = FakeBackupMarmot(accounts = listOf(account("alice")))

            val settledWorker = buildWorker(fake = fake, visitOverride = { HistoryBackupVisitOutcome.Settled })
            assertEquals(Result.success(), settledWorker.doWork())
            assertEquals(scheduled.id, activeWork().single().id)

            val retryWorker = buildWorker(fake = fake, visitOverride = { HistoryBackupVisitOutcome.Retry })
            assertEquals(Result.retry(), retryWorker.doWork())

            val failingWorker = buildWorker(fake = fake, visitOverride = { throw IOException("offline") })
            assertEquals(Result.retry(), failingWorker.doWork())
            assertEquals(scheduled.id, activeWork().single().id)
        }

    /** Cancellation propagates to WorkManager and closes any borrowed cold preflight client. */
    @Test
    fun cancellationPropagatesAndClosesColdClient() =
        runBlocking {
            val fake = FakeBackupMarmot(accounts = listOf(account("alice")))
            val worker =
                buildWorker(
                    fake = fake,
                    visitOverride = { throw CancellationException("constraints lost") },
                )

            var cancelled = false
            try {
                worker.doWork()
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
            assertEquals(1, fake.closes)
        }

    /** A context outside WhiteNoiseApplication succeeds without touching WorkManager or native state. */
    @Test
    fun foreignApplicationContextSucceeds() =
        runBlocking {
            val wrapped = ForeignApplicationContext(appContext)
            val worker =
                TestListenableWorkerBuilder
                    .from<HistoryBackupWorker>(wrapped, HistoryBackupWorker::class.java)
                    .build()
            assertEquals(Result.success(), worker.doWork())
        }

    /** All accounts with backups off or roster_unsupported return NotNeeded without reporting conditions or passes. */
    @Test
    fun runtimeVisitReturnsNotNeededWhenBackupsOffOrUnavailable() =
        runBlocking {
            val fake =
                FakeBackupMarmot(
                    accounts = listOf(account("off"), account("unsupported")),
                    enabledByAccount = mapOf("off" to false),
                    settingsErrorByAccount =
                        mapOf("unsupported" to MarmotKitException.Runtime("device group refused: roster_unsupported")),
                )
            var conditionReports = 0
            val outcome =
                runDueHistoryBackupsForRuntime(
                    marmot = fake.marmot,
                    accounts = fake.accounts,
                    setupEligibility = { true },
                    budgetMillis = 60_000L,
                    reportConditions = {
                        conditionReports += 1
                        true
                    },
                )

            assertTrue(outcome is HistoryBackupVisitOutcome.NotNeeded)
            assertEquals(0, conditionReports)
            assertTrue(fake.passesRun.isEmpty())
        }

    /** Enabled accounts run due passes while disabled and confirmed-pending accounts are skipped. */
    @Test
    fun runtimeVisitRunsPassesOnlyForEnabledEligibleAccounts() =
        runBlocking {
            val fake =
                FakeBackupMarmot(
                    accounts = listOf(account("enabled"), account("disabled"), account("pending")),
                    enabledByAccount = mapOf("enabled" to true, "disabled" to false, "pending" to true),
                )
            var conditionReports = 0
            val outcome =
                runDueHistoryBackupsForRuntime(
                    marmot = fake.marmot,
                    accounts = fake.accounts,
                    setupEligibility = { it.label != "pending" },
                    budgetMillis = 60_000L,
                    reportConditions = {
                        conditionReports += 1
                        true
                    },
                )

            assertEquals(HistoryBackupVisitOutcome.Settled, outcome)
            assertEquals(1, conditionReports)
            assertEquals(listOf("enabled"), fake.passesRun)
        }

    /** Unknown onboarding eligibility or transient settings failures retry instead of returning NotNeeded. */
    @Test
    fun runtimeVisitRetriesOnUncertainSetupOrSettingsRead() =
        runBlocking {
            val fake =
                FakeBackupMarmot(
                    accounts = listOf(account("uncertain")),
                    enabledByAccount = mapOf("uncertain" to false),
                )
            val unknownSetupOutcome =
                runDueHistoryBackupsForRuntime(
                    marmot = fake.marmot,
                    accounts = fake.accounts,
                    setupEligibility = { null },
                    budgetMillis = 60_000L,
                    reportConditions = { true },
                )
            assertEquals(HistoryBackupVisitOutcome.Retry, unknownSetupOutcome)

            val failingSettings =
                FakeBackupMarmot(
                    accounts = listOf(account("alice")),
                    settingsErrorByAccount =
                        mapOf("alice" to MarmotKitException.Runtime("device group refused: roster_unavailable")),
                )
            val unknownSettingsOutcome =
                runDueHistoryBackupsForRuntime(
                    marmot = failingSettings.marmot,
                    accounts = failingSettings.accounts,
                    setupEligibility = { true },
                    budgetMillis = 60_000L,
                    reportConditions = { true },
                )
            assertEquals(HistoryBackupVisitOutcome.Retry, unknownSettingsOutcome)
        }

    /** Condition failure and pass failure skip/retry without marking the visit settled. */
    @Test
    fun runtimeVisitRetriesOnConditionOrPassFailure() =
        runBlocking {
            val fake = FakeBackupMarmot(accounts = listOf(account("alice")), enabledByAccount = mapOf("alice" to true))
            assertEquals(
                HistoryBackupVisitOutcome.Retry,
                runDueHistoryBackupsForRuntime(
                    marmot = fake.marmot,
                    accounts = fake.accounts,
                    setupEligibility = { true },
                    budgetMillis = 60_000L,
                    reportConditions = { false },
                ),
            )
            assertTrue(fake.passesRun.isEmpty())

            val failingPass =
                FakeBackupMarmot(
                    accounts = listOf(account("alice")),
                    enabledByAccount = mapOf("alice" to true),
                    passErrorByAccount = mapOf("alice" to IOException("offline")),
                )
            assertEquals(
                HistoryBackupVisitOutcome.Retry,
                runDueHistoryBackupsForRuntime(
                    marmot = failingPass.marmot,
                    accounts = failingPass.accounts,
                    setupEligibility = { true },
                    budgetMillis = 60_000L,
                    reportConditions = { true },
                ),
            )
        }

    /** A failed maintenance admission requires retry and still gives eligible siblings a pass. */
    @Test
    fun runtimeVisitRetriesWhenAnAccountCouldNotResume() =
        runBlocking {
            val fake =
                FakeBackupMarmot(
                    accounts = listOf(account("alice"), account("bob")),
                    enabledByAccount = mapOf("alice" to true, "bob" to true),
                )
            val attempted = mutableListOf<String>()
            val outcome =
                runDueHistoryBackupsForRuntime(
                    marmot = fake.marmot,
                    accounts = fake.accounts,
                    setupEligibility = { true },
                    budgetMillis = 60_000L,
                    reportConditions = { true },
                    runPass = { account ->
                        attempted += account
                        account != "alice"
                    },
                )

            assertEquals(HistoryBackupVisitOutcome.Retry, outcome)
            assertEquals(listOf("alice", "bob"), attempted)
        }

    /** Budget expiry returns Retry while cancellation propagates cleanly. */
    @Test
    fun runtimeVisitRetriesOnBudgetExpiryAndPropagatesCancellation() =
        runBlocking {
            val hanging =
                FakeBackupMarmot(
                    accounts = listOf(account("alice")),
                    enabledByAccount = mapOf("alice" to true),
                    hangPass = true,
                )
            assertEquals(
                HistoryBackupVisitOutcome.Retry,
                runDueHistoryBackupsForRuntime(
                    marmot = hanging.marmot,
                    accounts = hanging.accounts,
                    setupEligibility = { true },
                    budgetMillis = 25L,
                    reportConditions = { true },
                ),
            )

            val cancelling =
                FakeBackupMarmot(
                    accounts = listOf(account("alice")),
                    enabledByAccount = mapOf("alice" to true),
                    passErrorByAccount = mapOf("alice" to CancellationException("stopped")),
                )
            var cancelled = false
            try {
                runDueHistoryBackupsForRuntime(
                    marmot = cancelling.marmot,
                    accounts = cancelling.accounts,
                    setupEligibility = { true },
                    budgetMillis = 60_000L,
                    reportConditions = { true },
                )
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
        }

    /** Admitted turnOff and confirmWords still invalidate scheduling on cancellation; retired owners do not. */
    @Test
    fun nativeAccessInvalidatesScheduleEvenIfCancelledAfterAdmission() =
        runBlocking {
            val fake =
                FakeBackupMarmot(
                    accounts = listOf(account("alice")),
                    turnOffError = CancellationException("screen disposed after admit"),
                )
            var invalidations = 0
            val retired =
                NativeHistoryBackupsAccess(
                    account = "alice",
                    marmot = fake.marmot,
                    owns = { false },
                    onSettingsChanged = { invalidations += 1 },
                )
            try {
                retired.turnOff()
            } catch (_: CancellationException) {
                // expected
            }
            assertEquals("retired owner must not invalidate before native admission", 0, invalidations)

            val active =
                NativeHistoryBackupsAccess(
                    account = "alice",
                    marmot = fake.marmot,
                    owns = { true },
                    onSettingsChanged = { invalidations += 1 },
                )
            try {
                active.turnOff()
            } catch (_: CancellationException) {
                // expected
            }
            assertEquals("admitted turnOff must invalidate even on cancellation", 1, invalidations)
        }

    private fun activeWork(): List<WorkInfo> {
        val scheduled = workManager.getWorkInfosForUniqueWork("history_backup").get()
        return scheduled.filterNot { it.state.isFinished }
    }

    private fun buildWorker(
        fake: FakeBackupMarmot,
        visitOverride: PerformHistoryBackupVisit,
    ): HistoryBackupWorker =
        TestListenableWorkerBuilder
            .from<HistoryBackupWorker>(appContext, HistoryBackupWorker::class.java)
            .setWorkerFactory(
                object : WorkerFactory() {
                    override fun createWorker(
                        appContext: Context,
                        workerClassName: String,
                        workerParameters: WorkerParameters,
                    ): ListenableWorker? {
                        if (workerClassName != HistoryBackupWorker::class.java.name) return null
                        val runtime =
                            BackgroundAccountWorkerRuntime(existingRuntime = { null }, openRuntime = { fake.open() })
                        return HistoryBackupWorker(appContext, workerParameters, visitOverride, runtime)
                    }
                },
            ).build()

    private fun account(
        label: String,
        signedOut: Boolean = false,
    ): AccountSummaryFfi =
        StateRecords.accountSummary(
            label = label,
            accountIdHex = "hex-$label",
            localSigning = true,
            externalSigning = false,
            signedOut = signedOut,
            running = !signedOut,
        )

    private class FakeBackupMarmot(
        val accounts: List<AccountSummaryFfi>,
        private val enabledByAccount: Map<String, Boolean> = emptyMap(),
        private val settingsErrorByAccount: Map<String, Throwable> = emptyMap(),
        private val passErrorByAccount: Map<String, Throwable> = emptyMap(),
        private val turnOffError: Throwable? = null,
        private val hangPass: Boolean = false,
    ) {
        var opens = 0
            private set
        var closes = 0
            private set
        val passesRun = mutableListOf<String>()

        val marmot: MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "listAccounts" -> accounts
                    "setRuntimeBackupBackgroundConditions" -> Unit
                    "backupSettings" -> {
                        val account = args[0] as String
                        val error = settingsErrorByAccount[account]
                        if (error != null) {
                            failSuspend(args, error)
                        } else {
                            BackupSettingsFfi(enabled = enabledByAccount[account] == true, thisDeviceWrites = true)
                        }
                    }
                    "runDueBackupPass" -> {
                        val account = args[0] as String
                        val error = passErrorByAccount[account]
                        when {
                            hangPass -> {
                                // Sleep past the 25ms test budget without leaving an uncancellable continuation hung.
                                Thread.sleep(100L)
                                BackgroundBackupOutcomeFfi.FINISHED_ATTEMPT
                            }
                            error != null -> failSuspend(args, error)
                            else -> {
                                passesRun += account
                                BackgroundBackupOutcomeFfi.FINISHED_ATTEMPT
                            }
                        }
                    }
                    "turnOffBackups" -> {
                        val error = turnOffError
                        if (error != null) failSuspend(args, error) else Unit
                    }
                    "shutdownAndClose" -> {
                        closes += 1
                        Unit
                    }
                    else -> error("unexpected native call: ${method.name}")
                }
            } as MarmotInterface

        fun open(): AppMarmotRuntime {
            opens += 1
            return AppMarmotRuntime("fixture", marmot)
        }

        /** Fails a proxied suspend method via its continuation so checked exceptions are not wrapped by Proxy. */
        private fun failSuspend(
            args: Array<Any?>,
            error: Throwable,
        ): Any {
            @Suppress("UNCHECKED_CAST")
            val continuation = args.last() as Continuation<Any?>
            continuation.resumeWith(kotlin.Result.failure(error))
            return COROUTINE_SUSPENDED
        }
    }

    private class ForeignApplicationContext(
        base: Context,
    ) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
    }
}
