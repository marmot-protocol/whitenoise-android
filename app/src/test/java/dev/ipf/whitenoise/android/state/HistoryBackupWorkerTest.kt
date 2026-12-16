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
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTestApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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

/** Verifies lightweight [HistoryBackupWorker] execution without constructing AppState or notification runtimes. */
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

    /** A cold visit with backups off leaves AppState uninitialized, skips backup passes, and cancels stale work. */
    @Test
    fun backupsOffCancelsStalePeriodicWorkWithoutConstructingAppState() =
        runBlocking {
            HistoryBackupWorker.reconcileSchedule(appContext, eligible = true).result.get()
            val previous = activeWork().single()
            val fake = FakeBackupMarmot(accounts = listOf(account("alice")), enabledByAccount = mapOf("alice" to false))
            var conditionReports = 0
            val worker =
                buildWorker(
                    fake = fake,
                    reportConditions = {
                        conditionReports += 1
                        true
                    },
                )

            assertNull(application.initializedAppState())
            assertEquals(Result.success(), worker.doWork())
            assertNull("worker must never construct AppState", application.initializedAppState())
            assertEquals(0, conditionReports)
            assertTrue(fake.passesRun.isEmpty())
            assertEquals(1, fake.opens)
            assertEquals(1, fake.closes)
            assertTrue(activeWork().isEmpty())
            assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(previous.id).get()?.state)
        }

    /** An empty signed-out cold inventory skips work, closes its temporary client, and cancels stale work. */
    @Test
    fun signedOutColdInventoryCancelsStalePeriodicWorkWithoutConstructingAppState() =
        runBlocking {
            HistoryBackupWorker.reconcileSchedule(appContext, eligible = true).result.get()
            val previous = activeWork().single()
            val fake = FakeBackupMarmot(accounts = listOf(account("alice", signedOut = true)))
            val worker = buildWorker(fake = fake)

            assertEquals(Result.success(), worker.doWork())
            assertNull(application.initializedAppState())
            assertTrue(fake.passesRun.isEmpty())
            assertEquals(1, fake.opens)
            assertEquals(1, fake.closes)
            assertTrue(activeWork().isEmpty())
            assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(previous.id).get()?.state)
        }

    /** Builds with device groups off (`roster_unsupported`) treat backups as off and cancel stale work. */
    @Test
    fun rosterUnsupportedCancelsStalePeriodicWork() =
        runBlocking {
            HistoryBackupWorker.reconcileSchedule(appContext, eligible = true).result.get()
            val previous = activeWork().single()
            val fake =
                FakeBackupMarmot(
                    accounts = listOf(account("alice")),
                    settingsErrorByAccount =
                        mapOf("alice" to MarmotKitException.Runtime("device group refused: roster_unsupported")),
                )
            val worker = buildWorker(fake = fake)

            assertEquals(Result.success(), worker.doWork())
            assertNull(application.initializedAppState())
            assertTrue(activeWork().isEmpty())
            assertEquals(WorkInfo.State.CANCELLED, workManager.getWorkInfoById(previous.id).get()?.state)
        }

    /** A cold visit with backups enabled reports conditions and runs passes directly against MDK without AppState. */
    @Test
    fun enabledColdVisitRunsDuePassesDirectlyWithoutConstructingAppState() =
        runBlocking {
            HistoryBackupWorker.reconcileSchedule(appContext, eligible = true).result.get()
            val scheduled = activeWork().single()
            val fake =
                FakeBackupMarmot(
                    accounts = listOf(account("enabled"), account("disabled"), account("pending")),
                    enabledByAccount = mapOf("enabled" to true, "disabled" to false, "pending" to true),
                    pendingSetupAccounts = setOf("pending"),
                )
            val worker =
                buildWorker(
                    fake = fake,
                    reportConditions = { marmot ->
                        HistoryBackupConditions.reportNow(marmot) { HistoryBackupFacts(wifi = true, charging = true) }
                    },
                )

            assertNull(application.initializedAppState())
            assertEquals(Result.success(), worker.doWork())
            assertNull("worker must never construct AppState", application.initializedAppState())
            assertEquals(listOf(true to true), fake.reportedConditions)
            assertEquals(listOf("enabled"), fake.passesRun)
            assertEquals(1, fake.opens)
            assertEquals(1, fake.closes)
            assertEquals(scheduled.id, activeWork().single().id)
        }

    /** A warm process visit reuses the existing live runtime without closing it or starting notification work. */
    @Test
    fun warmProcessReusesLiveRuntimeWithoutClosingIt() =
        runBlocking {
            val fake = FakeBackupMarmot(accounts = listOf(account("alice")), enabledByAccount = mapOf("alice" to true))
            val runtime =
                BackgroundAccountWorkerRuntime(
                    existingRuntime = { fake.marmot },
                    openRuntime = { error("must reuse existing runtime") },
                )
            val worker =
                buildWorker(
                    runtime = runtime,
                    reportConditions = { marmot ->
                        HistoryBackupConditions.reportNow(marmot) { HistoryBackupFacts(wifi = true, charging = true) }
                    },
                )

            assertEquals(Result.success(), worker.doWork())
            assertEquals(listOf(true to true), fake.reportedConditions)
            assertEquals(listOf("alice"), fake.passesRun)
            assertEquals(0, fake.opens)
            assertEquals(0, fake.closes)
        }

    /** A transient settings read failure preserves the schedule and asks WorkManager to retry. */
    @Test
    fun transientSettingsReadFailureRetriesWithoutCancellingSchedule() =
        runBlocking {
            HistoryBackupWorker.reconcileSchedule(appContext, eligible = true).result.get()
            val scheduled = activeWork().single()
            val fake =
                FakeBackupMarmot(
                    accounts = listOf(account("alice")),
                    settingsErrorByAccount =
                        mapOf("alice" to MarmotKitException.Runtime("device group refused: roster_unavailable")),
                )
            val worker = buildWorker(fake = fake)

            assertEquals(Result.retry(), worker.doWork())
            assertEquals(scheduled.id, activeWork().single().id)
            assertEquals(1, fake.closes)
        }

    /** Failed condition reporting skips passes and retries. */
    @Test
    fun conditionReportFailureSkipsPassesAndRetries() =
        runBlocking {
            val fake = FakeBackupMarmot(accounts = listOf(account("alice")), enabledByAccount = mapOf("alice" to true))
            val worker = buildWorker(fake = fake, reportConditions = { false })

            assertEquals(Result.retry(), worker.doWork())
            assertTrue(fake.passesRun.isEmpty())
            assertEquals(1, fake.closes)
        }

    /** A failing backup pass retries and closes the borrowed cold client. */
    @Test
    fun failingPassRetriesAndClosesColdClient() =
        runBlocking {
            val fake =
                FakeBackupMarmot(
                    accounts = listOf(account("alice")),
                    enabledByAccount = mapOf("alice" to true),
                    passErrorByAccount = mapOf("alice" to IOException("relay offline")),
                )
            val worker = buildWorker(fake = fake, reportConditions = { true })

            assertEquals(Result.retry(), worker.doWork())
            assertEquals(1, fake.closes)
        }

    /** Cancellation propagates to WorkManager and still closes the borrowed cold client. */
    @Test
    fun cancellationPropagatesAndClosesColdClient() =
        runBlocking {
            val fake =
                FakeBackupMarmot(
                    accounts = listOf(account("alice")),
                    enabledByAccount = mapOf("alice" to true),
                    passErrorByAccount = mapOf("alice" to CancellationException("constraints lost")),
                )
            val worker = buildWorker(fake = fake, reportConditions = { true })

            var cancelled = false
            try {
                worker.doWork()
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
            assertEquals(1, fake.closes)
        }

    /** A backup-state signal arriving mid-visit prevents a stale NotNeeded outcome from cancelling the schedule. */
    @Test
    fun concurrentSettingsSignalPreventsStaleSelfCancel() =
        runBlocking {
            HistoryBackupWorker.reconcileSchedule(appContext, eligible = true).result.get()
            val scheduled = activeWork().single()
            val fake =
                FakeBackupMarmot(
                    accounts = listOf(account("alice")),
                    enabledByAccount = mapOf("alice" to false),
                    onSettingsRead = { HistoryBackupScheduleSignals.invalidate() },
                )
            val worker = buildWorker(fake = fake)

            assertEquals(Result.success(), worker.doWork())
            assertEquals(scheduled.id, activeWork().single().id)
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

    private fun activeWork(): List<WorkInfo> {
        val scheduled = workManager.getWorkInfosForUniqueWork("history_backup").get()
        return scheduled.filterNot { it.state.isFinished }
    }

    private fun buildWorker(
        fake: FakeBackupMarmot,
        reportConditions: (suspend (MarmotInterface) -> Boolean)? = { true },
    ): HistoryBackupWorker =
        buildWorker(
            runtime = BackgroundAccountWorkerRuntime(existingRuntime = { null }, openRuntime = { fake.open() }),
            reportConditions = reportConditions,
        )

    private fun buildWorker(
        runtime: BackgroundAccountWorkerRuntime,
        reportConditions: (suspend (MarmotInterface) -> Boolean)? = { true },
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
                        return HistoryBackupWorker(appContext, workerParameters, runtime, reportConditions)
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
        private val accounts: List<AccountSummaryFfi>,
        private val enabledByAccount: Map<String, Boolean> = emptyMap(),
        private val pendingSetupAccounts: Set<String> = emptySet(),
        private val settingsErrorByAccount: Map<String, Throwable> = emptyMap(),
        private val passErrorByAccount: Map<String, Throwable> = emptyMap(),
        private val onSettingsRead: () -> Unit = {},
    ) {
        var opens = 0
            private set
        var closes = 0
            private set
        val reportedConditions = mutableListOf<Pair<Boolean, Boolean>>()
        val passesRun = mutableListOf<String>()

        val marmot: MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "listAccounts" -> accounts
                    "onboardingRecoveryRequired" -> false
                    "onboardingSnapshot" -> {
                        val account = args[0] as String
                        readySnapshot(account, ready = account !in pendingSetupAccounts)
                    }
                    "backupSettings" -> {
                        val account = args[0] as String
                        onSettingsRead()
                        val error = settingsErrorByAccount[account]
                        if (error != null) {
                            failSuspend(args, error)
                        } else {
                            BackupSettingsFfi(enabled = enabledByAccount[account] == true, thisDeviceWrites = true)
                        }
                    }
                    "setRuntimeBackupBackgroundConditions" -> {
                        reportedConditions += (args[0] as Boolean) to (args[1] as Boolean)
                        Unit
                    }
                    "runDueBackupPass" -> {
                        val account = args[0] as String
                        val error = passErrorByAccount[account]
                        if (error != null) {
                            failSuspend(args, error)
                        } else {
                            passesRun += account
                            BackgroundBackupOutcomeFfi.FINISHED_ATTEMPT
                        }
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

        private fun readySnapshot(
            account: String,
            ready: Boolean,
        ): OnboardingSnapshotFfi =
            OnboardingSnapshotFfi(
                accountIdHex = "hex-$account",
                recoveryEpoch = null,
                revision = 1u,
                ready = ready,
                steps = emptyList(),
                proposal = null,
                singleDeviceNotice = null,
                cancellationPending = false,
            )
    }

    private class ForeignApplicationContext(
        base: Context,
    ) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
    }
}
