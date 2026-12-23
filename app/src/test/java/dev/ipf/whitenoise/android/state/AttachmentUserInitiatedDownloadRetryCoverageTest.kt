package dev.ipf.whitenoise.android.state

import android.app.job.JobParameters
import android.content.Context
import android.os.PersistableBundle
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLog
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * End-to-end invariant gate for Android 14+ user-initiated attachment download retries (#5385).
 *
 * Drives [AttachmentUserInitiatedDownloadService] through its real [AttachmentUserInitiatedDownloadService.onStartJob]
 * and [AttachmentUserInitiatedDownloadService.onStopJob] lifecycle against the shared [AttachmentDownloadIntentStore],
 * [AttachmentDownloadJobRuns], and [AttachmentTransfers] ledger.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = dev.ipf.whitenoise.android.WorkerHostTestApplication::class)
@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentUserInitiatedDownloadRetryCoverageTest {
    private lateinit var application: WhiteNoiseApplication
    private lateinit var appContext: Context
    private val ledgerLines = mutableListOf<String>()
    private val ledger = AttachmentTransferLedger(log = { ledgerLines += it })
    private val request =
        AttachmentTransferRequest(
            accountRef = "account-a",
            groupIdHex = "ab".repeat(16),
            messageIdHex = "cd".repeat(32),
            attachmentIndex = 1,
            sourceMessageIdHex = "ef".repeat(32),
        )

    /** Initializes test WorkManager and installs a recording transfer ledger for each run. */
    @Before
    fun setUp() {
        application = ApplicationProvider.getApplicationContext()
        appContext = application.applicationContext
        WorkManagerTestInitHelper.initializeTestWorkManager(application)
        AttachmentTransfers.installForTest(ledger)
        ShadowLog.clear()
    }

    /** Restores the process-wide ledger after each test. */
    @After
    fun tearDown() {
        AttachmentTransfers.installForTest(null)
    }

    /** A transient transport error spends one retry, keeps interactive intent, reschedules, and succeeds on retry. */
    @Test
    fun transientTransportFailureReschedulesOnceAndSucceedsOnFollowUp() =
        runTest {
            val store = attachmentIntentStore(appContext)
            store.armInteractive(request)
            var attempts = 0
            val finished = mutableListOf<Boolean>()
            val notifications = mutableListOf<Int>()
            val service =
                buildService(
                    scope = backgroundScope,
                    finished = finished,
                    notifications = notifications,
                ) { _, _, _ ->
                    attempts += 1
                    if (attempts == 1) throw IOException("wifi to cellular switch")
                    true
                }
            val params = jobParameters(request)
            val revisionBefore = AttachmentDownloadJobEvents.revision.value

            assertTrue(service.onStartJob(params))
            runCurrent()

            assertEquals(listOf(true), finished)
            assertEquals(1, notifications.size)
            assertTrue("interactive intent must survive a retryable failure", store.isInteractive(request))
            assertTrue("retryable failure must spend the durable retry budget", store.hasSpentTransientRetry(request))
            assertEquals(0, ledger.liveCount())
            assertEquals(listOf("retrying"), ledgerLines.endOutcomes())
            assertTrue(AttachmentDownloadJobEvents.revision.value > revisionBefore)
            assertEquals(
                listOf("attachment_user_job_failed type=IOException"),
                ShadowLog
                    .getLogsForTag("DMAttachmentJob")
                    .map { it.msg }
                    .filter { it.startsWith("attachment_user_job_failed") },
            )

            // JobScheduler reschedules the job for its follow-up attempt, which now succeeds.
            assertTrue(service.onStartJob(params))
            runCurrent()

            assertEquals(listOf(true, false), finished)
            assertEquals(2, attempts)
            assertFalse("completed follow-up must clear interactive intent", store.isInteractive(request))
            assertFalse("completed follow-up must restore retry budget", store.hasSpentTransientRetry(request))
            assertEquals(0, ledger.liveCount())
            assertEquals(listOf("retrying", "completed"), ledgerLines.endOutcomes())
        }

    /** AttachmentReferenceNotReadyException is retryable and recovers cleanly on the rescheduled run. */
    @Test
    fun referenceNotReadyReschedulesOnceAndSucceedsOnFollowUp() =
        runTest {
            val store = attachmentIntentStore(appContext)
            store.armInteractive(request)
            var attempts = 0
            val finished = mutableListOf<Boolean>()
            val service =
                buildService(scope = backgroundScope, finished = finished) { _, _, _ ->
                    attempts += 1
                    if (attempts == 1) throw AttachmentReferenceNotReadyException()
                    true
                }
            val params = jobParameters(request)

            assertTrue(service.onStartJob(params))
            runCurrent()
            assertEquals(listOf(true), finished)
            assertTrue(store.isInteractive(request))
            assertTrue(store.hasSpentTransientRetry(request))
            assertEquals(listOf("retrying"), ledgerLines.endOutcomes())

            assertTrue(service.onStartJob(params))
            runCurrent()
            assertEquals(listOf(true, false), finished)
            assertFalse(store.isInteractive(request))
            assertFalse(store.hasSpentTransientRetry(request))
            assertEquals(listOf("retrying", "completed"), ledgerLines.endOutcomes())
        }

    /** Exhausting retry budget clears interactive intent, restores budget for a fresh tap, and skips reschedule. */
    @Test
    fun consecutiveTransientFailuresExhaustRetryBudgetAndClearInteractiveIntent() =
        runTest {
            val store = attachmentIntentStore(appContext)
            store.armInteractive(request)
            var attempts = 0
            val finished = mutableListOf<Boolean>()
            val service =
                buildService(scope = backgroundScope, finished = finished) { _, _, _ ->
                    attempts += 1
                    when (attempts) {
                        1 -> throw MarmotKitException.Runtime("request timed out")
                        else -> throw IOException("still disconnected")
                    }
                }
            val params = jobParameters(request)

            assertTrue(service.onStartJob(params))
            runCurrent()
            assertEquals(listOf(true), finished)
            assertTrue(store.isInteractive(request))
            assertTrue(store.hasSpentTransientRetry(request))

            assertTrue(service.onStartJob(params))
            runCurrent()
            assertEquals(listOf(true, false), finished)
            assertFalse("exhausted retry must clear interactive intent", store.isInteractive(request))
            assertFalse("exhausted retry must restore budget for a later tap", store.hasSpentTransientRetry(request))
            assertEquals(0, ledger.liveCount())
            assertEquals(listOf("retrying", "failed"), ledgerLines.endOutcomes())

            // A subsequent deliberate user tap gets a fresh retry budget.
            store.armInteractive(request)
            assertTrue(service.onStartJob(params))
            runCurrent()
            assertEquals(listOf(true, false, true), finished)
            assertTrue(store.isInteractive(request))
            assertTrue(store.hasSpentTransientRetry(request))
        }

    /** Terminal and non-retryable failures clear interactive intent immediately with zero reschedule. */
    @Test
    fun nonRetryableFailuresTerminateImmediatelyWithoutRescheduling() =
        runTest {
            val store = attachmentIntentStore(appContext)
            val terminalFailures =
                listOf(
                    NativeAttachmentTerminalException(AttachmentTransferStateFfi.UNAVAILABLE),
                    MarmotKitException.MediaUnfetchable("no eligible locator"),
                    MarmotKitException.InvalidMediaReference("corrupt reference"),
                    MarmotKitException.AttachmentAccountSignedOut(),
                    MarmotKitException.AttachmentModeRequired(),
                    MarmotKitException.Runtime("download returned HTTP 404"),
                    IllegalStateException("unexpected state"),
                )
            for (failure in terminalFailures) {
                ledgerLines.clear()
                store.armInteractive(request)
                val finished = mutableListOf<Boolean>()
                val service = buildService(scope = backgroundScope, finished = finished) { _, _, _ -> throw failure }

                assertTrue(service.onStartJob(jobParameters(request)))
                runCurrent()

                assertEquals(
                    "terminal ${failure.javaClass.simpleName} must not reschedule",
                    listOf(false),
                    finished,
                )
                assertFalse("terminal failure must clear interactive intent", store.isInteractive(request))
                assertFalse("terminal failure must leave retry budget clear", store.hasSpentTransientRetry(request))
                assertEquals(0, ledger.liveCount())
                assertEquals(listOf("failed"), ledgerLines.endOutcomes())
            }
        }

    /** A completed download whose body was not retained ends terminally without rescheduling. */
    @Test
    fun nonRetainedBodyTerminatesWithoutRescheduling() =
        runTest {
            val store = attachmentIntentStore(appContext)
            store.armInteractive(request)
            val finished = mutableListOf<Boolean>()
            val service = buildService(scope = backgroundScope, finished = finished) { _, _, _ -> false }

            assertTrue(service.onStartJob(jobParameters(request)))
            runCurrent()

            assertEquals(listOf(false), finished)
            assertFalse(store.isInteractive(request))
            assertFalse(store.hasSpentTransientRetry(request))
            assertEquals(0, ledger.liveCount())
            assertEquals(listOf("failed"), ledgerLines.endOutcomes())
            assertTrue(
                ShadowLog.getLogsForTag("DMAttachmentJob").any { it.msg == "attachment_user_job_not_retained" },
            )
        }

    /** System onStopJob preemption preserves interactive intent and retry state without calling jobFinished. */
    @Test
    fun onStopJobPreemptionPreservesInteractiveIntentAndRetryStateBeforeAndAfterSpendingBudget() =
        runTest {
            val store = attachmentIntentStore(appContext)
            store.armInteractive(request)
            val firstEntered = CompletableDeferred<Unit>()
            val thirdEntered = CompletableDeferred<Unit>()
            var attempt = 0
            val finished = mutableListOf<Boolean>()
            val service =
                buildService(scope = backgroundScope, finished = finished) { _, _, _ ->
                    attempt += 1
                    when (attempt) {
                        1 -> {
                            firstEntered.complete(Unit)
                            awaitCancellation()
                        }
                        2 -> throw IOException("transient failure after first preemption")
                        3 -> {
                            thirdEntered.complete(Unit)
                            awaitCancellation()
                        }
                        else -> throw IOException("transient failure after spent-budget preemption")
                    }
                }
            val params = jobParameters(request)

            // Preemption while retry budget is unspent keeps both interactive intent and the unspent budget.
            assertTrue(service.onStartJob(params))
            runCurrent()
            firstEntered.await()
            assertEquals(1, ledger.liveCount())
            assertTrue("onStopJob must reschedule while still interactive", service.onStopJob(params))
            runCurrent()
            assertTrue("onStopJob preemption must never call jobFinished", finished.isEmpty())
            assertTrue(store.isInteractive(request))
            assertFalse("preemption must not burn transient retry budget", store.hasSpentTransientRetry(request))
            assertEquals(0, ledger.liveCount())

            // Next run spends the single transient retry budget.
            assertTrue(service.onStartJob(params))
            runCurrent()
            assertEquals(listOf(true), finished)
            assertTrue(store.isInteractive(request))
            assertTrue(store.hasSpentTransientRetry(request))

            // Preemption after retry budget is already spent still reschedules without clearing intent or budget.
            assertTrue(service.onStartJob(params))
            runCurrent()
            thirdEntered.await()
            assertTrue("preemption with spent budget must still reschedule", service.onStopJob(params))
            runCurrent()
            assertEquals(listOf(true), finished)
            assertTrue(store.isInteractive(request))
            assertTrue(store.hasSpentTransientRetry(request))
            assertEquals(0, ledger.liveCount())

            // The resumed attempt after spent-budget preemption exhausts on another transient failure.
            assertTrue(service.onStartJob(params))
            runCurrent()
            assertEquals(listOf(true, false), finished)
            assertFalse(store.isInteractive(request))
            assertFalse(store.hasSpentTransientRetry(request))
            assertEquals(listOf("stopped", "retrying", "stopped", "failed"), ledgerLines.endOutcomes())
        }

    /** Explicit user cancel stops and refuses reschedule both on onStopJob and on a racing transient failure. */
    @Test
    fun explicitCancelClearsIntentAndPreventsRescheduleBothViaOnStopJobAndTransientRace() =
        runTest {
            val store = attachmentIntentStore(appContext)
            store.armInteractive(request)
            val entered = CompletableDeferred<Unit>()
            val finishedStop = mutableListOf<Boolean>()
            val stopService =
                buildService(scope = backgroundScope, finished = finishedStop) { _, _, _ ->
                    entered.complete(Unit)
                    awaitCancellation()
                }
            val params = jobParameters(request)

            assertTrue(stopService.onStartJob(params))
            runCurrent()
            entered.await()

            AttachmentDownloadWorker.cancelForRequest(appContext, request)
            assertFalse("onStopJob after user cancel must not reschedule", stopService.onStopJob(params))
            runCurrent()

            assertTrue(finishedStop.isEmpty())
            assertFalse(store.isInteractive(request))
            assertFalse(store.hasSpentTransientRetry(request))
            assertEquals(0, ledger.liveCount())

            // Race case: download throws a transient error right after cancelForRequest cleared interactive intent
            // before onStopJob arrives. Atomic settlement must neither spend retry nor request rescheduling.
            ledgerLines.clear()
            store.armInteractive(request)
            val releaseFailure = CompletableDeferred<Unit>()
            val finishedRace = mutableListOf<Boolean>()
            val raceService =
                buildService(scope = backgroundScope, finished = finishedRace) { _, _, _ ->
                    releaseFailure.await()
                    throw IOException("socket closed during cancel")
                }

            assertTrue(raceService.onStartJob(params))
            runCurrent()
            AttachmentDownloadWorker.cancelForRequest(appContext, request)
            releaseFailure.complete(Unit)
            runCurrent()

            assertEquals(listOf(false), finishedRace)
            assertFalse(store.isInteractive(request))
            assertFalse(store.hasSpentTransientRetry(request))
            assertEquals(0, ledger.liveCount())
            assertEquals(listOf("failed"), ledgerLines.endOutcomes())
        }

    /** A stale run whose generation was cancelled and re-armed cannot clear the new tap or burn its retry budget. */
    @Test
    fun cancelledThenRearmedGenerationCannotHaveItsIntentClearedOrRetrySpentByStaleRun() =
        runTest {
            val store = attachmentIntentStore(appContext)
            store.armInteractive(request)
            val releaseStale = CompletableDeferred<Unit>()
            val finished = mutableListOf<Boolean>()
            val service =
                buildService(scope = backgroundScope, finished = finished) { _, _, _ ->
                    releaseStale.await()
                    throw IOException("stale generation transient error")
                }

            assertTrue(service.onStartJob(jobParameters(request)))
            runCurrent()

            // Cancel old generation, then immediately re-arm a fresh interactive tap before stale run completes.
            store.revokeTransfer(request)
            store.armInteractive(request)
            releaseStale.complete(Unit)
            runCurrent()

            assertEquals("superseded run must reschedule for the new generation", listOf(true), finished)
            assertTrue("new generation interactive intent must remain armed", store.isInteractive(request))
            assertFalse(
                "stale failure must not spend the new generation's retry budget",
                store.hasSpentTransientRetry(request),
            )
            assertEquals(listOf("retrying"), ledgerLines.endOutcomes())
        }

    /** A durable job that saw REMOVED cannot finish the replacement native Retry's intent. */
    @Test
    fun removedJobReschedulesAfterNativeRetryIsAccepted() =
        runTest {
            val store = attachmentIntentStore(appContext)
            val firstRun = store.armInteractive(request)
            val finishRemovedRun = CompletableDeferred<Unit>()
            val finished = mutableListOf<Boolean>()
            val service =
                buildService(scope = backgroundScope, finished = finished) { _, _, _ ->
                    finishRemovedRun.await()
                    throw NativeAttachmentTerminalException(AttachmentTransferStateFfi.REMOVED)
                }

            assertTrue(service.onStartJob(jobParameters(request)))
            runCurrent()
            store.restoreAutomatic(request)
            val nextRun = store.armInteractive(request)
            assertTrue(nextRun > firstRun)
            finishRemovedRun.complete(Unit)
            runCurrent()

            assertEquals(listOf(true), finished)
            assertTrue(store.isInteractive(request))
            assertFalse(store.hasSpentTransientRetry(request))
        }

    /** Skipped runs finish when still non-interactive and reschedule without burning retry when re-armed. */
    @Test
    fun skippedRunCoversBothNonInteractiveFinishAndConcurrentRearmReschedule() =
        runTest {
            val store = attachmentIntentStore(appContext)
            store.setInteractive(request, interactive = false)
            store.spendTransientRetry(request)
            var downloads = 0
            val finished = mutableListOf<Boolean>()
            val service =
                buildService(scope = backgroundScope, finished = finished) { _, _, _ ->
                    downloads += 1
                    true
                }

            assertTrue(service.onStartJob(jobParameters(request)))
            runCurrent()
            assertEquals(0, downloads)
            assertEquals(listOf(false), finished)
            assertFalse(store.isInteractive(request))
            assertFalse("stale skipped run must clear any stray retry mark", store.hasSpentTransientRetry(request))
            assertEquals(listOf("completed"), ledgerLines.endOutcomes())

            // Atomic settlement for a skipped run (startedGeneration == null) when a concurrent fresh tap re-armed.
            store.armInteractive(request)
            val settlement =
                store.settleUserInitiatedRun(
                    request = request,
                    startedGeneration = null,
                    outcome = UserInitiatedDownloadOutcome.Skipped,
                )
            assertTrue("re-armed skip must reschedule", settlement.wantsReschedule)
            assertEquals(AttachmentTransferOutcome.Retrying, settlement.ledgerOutcome)
            assertTrue(store.isInteractive(request))
            assertFalse("re-armed skip must not burn retry budget", store.hasSpentTransientRetry(request))
        }

    /** A cancelled shared fetch while the job itself stays active ends terminally without rescheduling. */
    @Test
    fun cancelledSharedFetchFinishesJobTerminallyAndClearsInteractiveIntent() =
        runTest {
            val store = attachmentIntentStore(appContext)
            store.armInteractive(request)
            val finished = mutableListOf<Boolean>()
            val service =
                buildService(scope = backgroundScope, finished = finished) { _, _, _ ->
                    CompletableDeferred<Boolean>()
                        .apply { cancel(CancellationException("shared fetch stopped")) }
                        .await()
                }

            assertTrue(service.onStartJob(jobParameters(request)))
            runCurrent()

            assertEquals(listOf(false), finished)
            assertFalse(store.isInteractive(request))
            assertFalse(store.hasSpentTransientRetry(request))
            assertEquals(0, ledger.liveCount())
            assertEquals(listOf("failed"), ledgerLines.endOutcomes())
        }

    /** A stale unwinding run replaced by a newer onStartJob cannot clear intent, spend retry, or call jobFinished. */
    @Test
    fun replacementJobStartPreventsStaleUnwindingRunFromClearingIntentOrFinishingJob() =
        runTest {
            val store = attachmentIntentStore(appContext)
            store.armInteractive(request)
            val releaseOldRun = CompletableDeferred<Unit>()
            val releaseReplacement = CompletableDeferred<Unit>()
            var runNumber = 0
            val finished = mutableListOf<Boolean>()
            val service =
                buildService(scope = backgroundScope, finished = finished) { _, _, _ ->
                    runNumber += 1
                    if (runNumber == 1) {
                        withContext(NonCancellable) {
                            releaseOldRun.await()
                            throw IllegalStateException("stale terminal failure")
                        }
                    } else {
                        releaseReplacement.await()
                        true
                    }
                }
            val params = jobParameters(request)

            assertTrue(service.onStartJob(params))
            runCurrent()
            assertTrue(service.onStartJob(params))
            runCurrent()

            releaseOldRun.complete(Unit)
            runCurrent()
            assertTrue("stale run must not finish replacement job", finished.isEmpty())
            assertTrue("stale run must not clear replacement interactive intent", store.isInteractive(request))
            assertFalse(store.hasSpentTransientRetry(request))
            assertEquals(1, ledger.liveCount())

            releaseReplacement.complete(Unit)
            runCurrent()
            assertEquals(listOf(false), finished)
            assertFalse(store.isInteractive(request))
            assertEquals(0, ledger.liveCount())
            assertEquals(listOf("completed"), ledgerLines.endOutcomes())
        }

    /** Completion callbacks run outside AttachmentDownloadJobRuns' monitor lock so competing threads never block. */
    @Test
    fun jobRunsInvokesCompletionCallbackOutsideItsMonitorLock() =
        runTest {
            val runs = AttachmentDownloadJobRuns(backgroundScope)
            val callbackEntered = CountDownLatch(1)
            val competingFinished = CountDownLatch(1)
            val competingSucceeded = AtomicBoolean(false)
            val competing =
                Thread(
                    {
                        assertTrue(callbackEntered.await(LOCK_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                        val other =
                            runs.start(
                                jobId = 8,
                                download = { awaitCancellation() },
                                onCancelledFetch = { },
                                onFinished = {},
                            )
                        competingSucceeded.set(runs.stop(8) && other.isCancelled)
                        competingFinished.countDown()
                    },
                    "job-runs-lock-probe",
                )
            competing.start()
            try {
                runs.start(
                    jobId = 7,
                    download = { "done" },
                    onCancelledFetch = { "cancelled" },
                    onFinished = {
                        callbackEntered.countDown()
                        assertTrue(
                            "competing thread must acquire registry lock while onFinished is running",
                            competingFinished.await(LOCK_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                        )
                    },
                )
                runCurrent()
                assertTrue(competingSucceeded.get())
            } finally {
                competing.join(TimeUnit.SECONDS.toMillis(LOCK_PROBE_TIMEOUT_SECONDS))
            }
        }

    /** Real WhiteNoiseAppState.enqueueAttachmentDownload resets stale automatic retry marks on fresh taps only. */
    @Test
    fun appStateFreshExplicitTapResetsStaleAutomaticRetryBudgetWhileDuplicateInteractiveTapDoesNot() {
        val store = attachmentIntentStore(appContext)
        store.setInteractive(request, interactive = false)
        store.spendTransientRetry(request)
        assertTrue(store.hasSpentTransientRetry(request))

        val state = application.appState
        assertFalse("Attachment fixtures must not start live platform services", state.startPlatformServices)
        state.enqueueAttachmentDownload(
            request = request,
            priority = AttachmentDownloadPriority.Interactive,
        )
        assertTrue(store.isInteractive(request))
        assertFalse(
            "fresh production tap through AppState must reset stale automatic retry budget",
            store.hasSpentTransientRetry(request),
        )

        store.spendTransientRetry(request)
        state.enqueueAttachmentDownload(
            request = request,
            priority = AttachmentDownloadPriority.Interactive,
        )
        assertTrue(
            "duplicate interactive tap through AppState must preserve spent retry budget",
            store.hasSpentTransientRetry(request),
        )
    }

    /** Production service and app entry points wire atomic retry settlement and jobFinished rescheduling. */
    @Test
    fun productionServiceWiresSharedRetryPolicyIntoJobFinished() {
        val serviceSource =
            appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/state/AttachmentUserInitiatedDownloadService.kt",
            )
        val interactiveSource =
            appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/state/AttachmentDownloadInteractiveState.kt",
            )
        val appStateSource =
            appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/state/AppState.kt",
            )
        val onStartBody = serviceSource.functionBody("onStartJob")
        val finishRunBody = serviceSource.functionBody("finishRun")
        val completeBody = serviceSource.functionBody("completeJob")
        val settleFailureBody = interactiveSource.functionBody("settleFailureRunLocked")
        val enqueueBody = appStateSource.functionBody("enqueueAttachmentDownload")

        assertTrue(
            "onStartJob must pass run completion to finishRun with per-run token",
            onStartBody.contains("finishRun(request, params, token, runResult)"),
        )
        assertTrue(
            "finishRun must commit outcomes via finishUserInitiatedAttachmentDownload",
            finishRunBody.contains("finishUserInitiatedAttachmentDownload("),
        )
        assertTrue(
            "finishRun must pass settlement.wantsReschedule into completeJob",
            finishRunBody.contains("completeJob(params, settlement.wantsReschedule)"),
        )
        assertFalse(
            "onStartJob must not hardcode jobFinished(params, false)",
            onStartBody.contains("jobFinished(params, false)"),
        )
        assertTrue(
            "completeJob must call JobService.jobFinished with wantsReschedule",
            completeBody.contains("jobFinished(params, wantsReschedule)"),
        )
        assertTrue(
            "settleFailureRunLocked must use shared shouldRetryAttachmentDownloadWork",
            settleFailureBody.contains("shouldRetryAttachmentDownloadWork("),
        )
        assertTrue(
            "AppState.enqueueAttachmentDownload must arm interactive transfers atomically",
            enqueueBody.contains("attachmentDownloadIntents.armInteractive(request)"),
        )
    }

    /** Creates an attached Robolectric [AttachmentUserInitiatedDownloadService] recording completion flags. */
    private fun buildService(
        scope: CoroutineScope,
        finished: MutableList<Boolean>,
        notifications: MutableList<Int> = mutableListOf(),
        download: PerformDurableAttachmentDownload,
    ): AttachmentUserInitiatedDownloadService {
        val service =
            AttachmentUserInitiatedDownloadService(
                scope = scope,
                performDownloadOverride = download,
                postNotificationOverride = { _, notificationId, _, _ -> notifications += notificationId },
                finishJobOverride = { _, wantsReschedule -> finished += wantsReschedule },
            )
        return ServiceController.of(service, null).create().get()
    }

    /** Constructs real [JobParameters] carrying the validated [request] extras and stable job id. */
    private fun jobParameters(request: AttachmentTransferRequest): JobParameters {
        val jobId = attachmentJobId(request)
        val extras: PersistableBundle = attachmentJobExtras(request)
        val params = Shadow.newInstanceOf(JobParameters::class.java)
        JobParameters::class.java.getDeclaredField("jobId").apply {
            isAccessible = true
            setInt(params, jobId)
        }
        JobParameters::class.java.getDeclaredField("extras").apply {
            isAccessible = true
            set(params, extras)
        }
        assertEquals(jobId, params.jobId)
        assertEquals(request, decodeAttachmentJobExtras(params.extras))
        return params
    }
}

private const val LOCK_PROBE_TIMEOUT_SECONDS = 5L
