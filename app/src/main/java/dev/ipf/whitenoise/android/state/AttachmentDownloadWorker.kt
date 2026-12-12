package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.common.util.concurrent.ListenableFuture
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Durable owner for received attachments of every type and for explicit downloads. Foreground UI
 * callers still join the same app-level in-flight Deferred; this worker keeps intent across process
 * death, re-checks automatic policy when running, and verifies local retention before succeeding.
 */
class AttachmentDownloadWorker : CoroutineWorker {
    private val performDownloadOverride: PerformDurableAttachmentDownload?

    constructor(
        appContext: Context,
        params: WorkerParameters,
    ) : this(appContext, params, null)

    internal constructor(
        appContext: Context,
        params: WorkerParameters,
        performDownloadOverride: PerformDurableAttachmentDownload?,
    ) : super(appContext, params) {
        this.performDownloadOverride = performDownloadOverride
    }

    /** Resumes a durable download and drops any recorded network wait once the work finishes. */
    override suspend fun doWork(): Result =
        runWork().also { result ->
            val request = AttachmentDownloadWorkData.decode(inputData)
            if (request != null && result != Result.retry()) {
                runCatching { AutomaticAttachmentNetworkWaits.get(applicationContext).forget(request) }
            }
        }

    /** Decides and runs one durable attempt for the encoded request. */
    private suspend fun runWork(): Result {
        val request = AttachmentDownloadWorkData.decode(inputData)
        val application = applicationContext as? WhiteNoiseApplication
        return if (request == null || application == null) {
            Result.failure()
        } else if (AttachmentDownloadWorkData.isRetired(inputData)) {
            Result.success()
        } else {
            val intentStore = attachmentIntentStore(applicationContext)
            val priority = intentStore.priorityFor(request)
            if (isAutomaticBlocked(intentStore, request, priority)) {
                val reason = if (intentStore.isAutomaticPaused(request.accountRef)) "paused" else "cancelled"
                Log.i(TAG, "attachment_work_skipped reason=$reason")
                intentStore.resetTransientRetry(request)
                Result.success()
            } else {
                val ordinary = priority == AttachmentDownloadPriority.Automatic
                if (ordinary && !AttachmentDownloadWorkData.hasInterruptionBackoff(inputData)) {
                    adoptInterruptionBackoff(request)
                }
                runTransfer(application, request, priority, intentStore)
            }
        }
    }

    /** Runs the durable transfer with or without foreground promotion, always closing its ledger token. */
    private suspend fun runTransfer(
        application: WhiteNoiseApplication,
        request: AttachmentTransferRequest,
        priority: AttachmentDownloadPriority,
        intentStore: AttachmentDownloadIntentStore,
    ): Result {
        val ledger = AttachmentTransfers.ledger
        val token =
            if (shouldPromoteAttachmentWorker(priority, application.hasStartedAppActivity, Build.VERSION.SDK_INT)) {
                ledger.admitPromotedWorker(attachmentJobId(request), runAttemptCount) {
                    setForeground(attachmentWorkForegroundInfo(applicationContext, request))
                }
            } else {
                null
            }
        var outcome = AttachmentTransferOutcome.Stopped
        try {
            return performDownload(application, request, priority, intentStore).also { outcome = outcomeOf(it) }
        } finally {
            token?.let { ledger.end(it, outcome) }
        }
    }

    private fun outcomeOf(result: Result): AttachmentTransferOutcome =
        when (result) {
            Result.success() -> AttachmentTransferOutcome.Completed
            Result.retry() -> AttachmentTransferOutcome.Retrying
            else -> AttachmentTransferOutcome.Failed
        }

    /** Keeps scheduler interruption distinct from terminal acquisition so only completed runs retire intent. */
    @Suppress("SuspendFunSwallowedCancellation") // Shared-fetch cancel finishes transfer while active; stop rethrows.
    private suspend fun performDownload(
        application: WhiteNoiseApplication,
        request: AttachmentTransferRequest,
        priority: AttachmentDownloadPriority,
        intentStore: AttachmentDownloadIntentStore,
    ): Result =
        try {
            if (!durableDownload(application, request, priority)) {
                Log.w(TAG, "durable_attachment_download_not_retained")
                finishTransfer(intentStore, request, Result.failure())
            } else {
                finishTransfer(intentStore, request, Result.success())
            }
        } catch (deferred: AttachmentAutomaticPolicyDeferredException) {
            val retry = deferred.hold.waits
            Log.i(
                TAG,
                "attachment_work_policy_deferred type=${deferred.type?.preferenceKey ?: "unknown"} " +
                    "reason=${deferred.hold.reason} retry=$retry",
            )
            if (retry) {
                narrowAutomaticNetwork(request, deferred.type, deferred.networkType)
                Result.retry()
            } else {
                intentStore.resetTransientRetry(request)
                runCatching { AutomaticAttachmentNetworkWaits.get(applicationContext).forget(request) }
                Result.success()
            }
        } catch (_: AttachmentPermissionPendingException) {
            Log.i(TAG, "attachment_work_permission_pending run_attempt=$runAttemptCount")
            Result.retry()
        } catch (cancel: CancellationException) {
            // A cancelled shared fetch finishes this worker; scheduler cancellation propagates and retains intent.
            if (!currentCoroutineContext().isActive) {
                val reason =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) stopReason.toString() else "unavailable"
                Log.w(TAG, "attachment_work_stopped reason=$reason run_attempt=$runAttemptCount")
                throw cancel
            }
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "attachment_fetch_cancelled type=${cancel.javaClass.simpleName}")
            finishTransfer(intentStore, request, Result.failure())
        } catch (expectedFailure: Throwable) {
            val state = expectedFailure.terminalStateLogSuffix()
            Log.w(TAG, "durable_attachment_download_failed type=${expectedFailure.javaClass.simpleName}$state")
            if (shouldRetryAttachmentDownloadWork(intentStore.hasSpentTransientRetry(request), expectedFailure)) {
                intentStore.spendTransientRetry(request)
                Result.retry()
            } else {
                intentStore.setInteractive(request, interactive = false)
                intentStore.resetTransientRetry(request)
                Result.failure()
            }
        }

    private fun finishTransfer(
        intentStore: AttachmentDownloadIntentStore,
        request: AttachmentTransferRequest,
        result: Result,
    ): Result {
        intentStore.setInteractive(request, interactive = false)
        intentStore.resetTransientRetry(request)
        return result
    }

    private suspend fun durableDownload(
        application: WhiteNoiseApplication,
        request: AttachmentTransferRequest,
        priority: AttachmentDownloadPriority,
    ): Boolean {
        val override = performDownloadOverride
        if (override != null) return override(application, request, priority)
        withContext(Dispatchers.Main.immediate) { application.appState.ensureNotificationRuntimeStarted() }
        return application.appState.downloadAttachmentForDurableWork(request = request, priority = priority)
    }

    /** Narrows this automatic work's network constraint for its next run through the shared wait registry. */
    private fun narrowAutomaticNetwork(
        request: AttachmentTransferRequest,
        type: MediaAutoDownloadType?,
        networkType: NetworkType,
    ) {
        runCatching {
            AutomaticAttachmentNetworkWaits
                .get(applicationContext)
                .narrow(WorkManager.getInstance(applicationContext), request, type, id, networkType)
        }.onFailure { Log.w(TAG, "attachment_network_narrowing_failed") }
    }

    /** Upgrades a pre-backoff spec in place by id so cancelled work can never be recreated. */
    private fun adoptInterruptionBackoff(request: AttachmentTransferRequest) {
        runCatching {
            WorkManager
                .getInstance(applicationContext)
                .updateWork(buildRequest(request, AttachmentDownloadPriority.Automatic, id))
        }.onFailure { Log.w(TAG, "attachment_backoff_adoption_failed") }
    }

    companion object {
        private const val TAG = "DMAttachmentWorker"
        internal const val BACKOFF_SECONDS = 30L
        private const val EXPLICIT_LOOKUP_RETRIES = 1
        internal const val RETIRED_TAG = "attachment_download_retired"

        @Volatile
        internal var receiptSettleExecutor: Executor = Dispatchers.IO.asExecutor()

        @Volatile
        internal var uniqueWorkEnqueuer: (WorkManager, String, OneTimeWorkRequest) -> Operation =
            { manager, name, work -> manager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, work) }
        private val explicitFence = ExplicitEnqueueFence()

        /** Builds the durable request for one transfer; automatic work opts into interruption backoff. */
        internal fun buildRequest(
            request: AttachmentTransferRequest,
            priority: AttachmentDownloadPriority,
            id: UUID? = null,
            networkType: NetworkType = NetworkType.CONNECTED,
        ): OneTimeWorkRequest {
            val ordinary = priority == AttachmentDownloadPriority.Automatic
            return OneTimeWorkRequestBuilder<AttachmentDownloadWorker>()
                .setInputData(AttachmentDownloadWorkData.encode(request, interruptionBackoff = ordinary))
                .setConstraints(
                    Constraints
                        .Builder()
                        .setRequiredNetworkType(if (ordinary) networkType else NetworkType.CONNECTED)
                        .setRequiresStorageNotLow(true)
                        .build(),
                ).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
                .addTag(attachmentIdentityTag(request))
                .addTag(attachmentAccountTag(request.accountRef))
                .apply {
                    if (id != null) setId(id)
                    if (ordinary) {
                        addTag(attachmentAutomaticAccountTag(request.accountRef))
                        setBackoffForSystemInterruptions()
                    }
                }.build()
        }

        /** Retires work by replacing it with an inert spec so WorkManager 2.12.0 cannot resurrect it. */
        internal fun retireWork(
            context: Context,
            request: AttachmentTransferRequest,
        ) {
            runCatching {
                WorkManager
                    .getInstance(context)
                    .enqueueUniqueWork(
                        attachmentDownloadWorkName(request),
                        ExistingWorkPolicy.REPLACE,
                        buildRetirementRequest(request),
                    )
            }.onFailure { Log.w(TAG, "attachment_download_retire_failed") }
        }

        /** Builds the inert spec that replaces retired work and carries [RETIRED_TAG]. */
        internal fun buildRetirementRequest(
            request: AttachmentTransferRequest,
            constraints: Constraints = Constraints.NONE,
        ): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<AttachmentDownloadWorker>()
                .setInputData(AttachmentDownloadWorkData.encode(request, retired = true))
                .setConstraints(constraints)
                .addTag(attachmentIdentityTag(request))
                .addTag(attachmentAccountTag(request.accountRef))
                .addTag(RETIRED_TAG)
                .build()

        /** Persists one transfer as unique WorkManager work or a user-initiated job on Android 14+. */
        internal fun enqueue(
            context: Context,
            request: AttachmentTransferRequest,
            priority: AttachmentDownloadPriority = AttachmentDownloadPriority.Automatic,
            userVisible: Boolean = false,
            networkType: NetworkType = NetworkType.CONNECTED,
            type: MediaAutoDownloadType? = null,
            onAutomaticNotQueued: (() -> Unit)? = null,
        ) {
            val appContext = context.applicationContext
            val intentStore = attachmentIntentStore(appContext)
            if (isAutomaticBlocked(intentStore, request, priority)) {
                onAutomaticNotQueued?.invoke()
                return
            }
            if (priority == AttachmentDownloadPriority.Interactive) {
                intentStore.restoreAutomatic(request)
                intentStore.setInteractive(request, interactive = true)
                if (
                    attachmentExecutionClass(priority, userVisible, Build.VERSION.SDK_INT) ==
                    AttachmentExecutionClass.UserInitiatedJob &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                    AttachmentUserInitiatedDownloads.schedule(appContext, request)
                ) {
                    retireWork(appContext, request)
                    return
                }
                val work = buildRequest(request, priority, networkType = networkType)
                enqueueExplicit(appContext, request, work, intentStore)
            } else {
                enqueueAutomatic(appContext, request, priority, networkType, type, onAutomaticNotQueued)
            }
        }

        /** Queues [request] as KEEP automatic work on [networkType], recording narrowed waits before enqueue. */
        @Suppress("LongParameterList") // The same inputs [enqueue] received for the automatic branch.
        private fun enqueueAutomatic(
            appContext: Context,
            request: AttachmentTransferRequest,
            priority: AttachmentDownloadPriority,
            networkType: NetworkType,
            type: MediaAutoDownloadType?,
            onAutomaticNotQueued: (() -> Unit)?,
        ) {
            val manager = WorkManager.getInstance(appContext)
            val waits = AutomaticAttachmentNetworkWaits.get(appContext)
            val registration =
                type?.let {
                    runCatching { waits.register(request, it, networkType) }
                        .onFailure { Log.w(TAG, "attachment_network_wait_unsaved") }
                        .getOrDefault(AutomaticAttachmentNetworkWaits.Registration.Failed)
                }
            val registered = registration == AutomaticAttachmentNetworkWaits.Registration.Created
            val effectiveNetwork =
                if (registration == AutomaticAttachmentNetworkWaits.Registration.Failed) {
                    NetworkType.CONNECTED
                } else {
                    networkType
                }
            val queued = buildRequest(request, priority, networkType = effectiveNetwork)
            val notQueued = {
                if (registered) runCatching { waits.forget(request) }
                onAutomaticNotQueued?.invoke()
                Log.w(TAG, "attachment_download_enqueue_failed")
            }
            runCatching {
                uniqueWorkEnqueuer(manager, attachmentDownloadWorkName(request), queued)
            }.onSuccess { operation ->
                val settle =
                    Runnable {
                        if (runCatching { operation.result.get() }.isFailure) {
                            notQueued()
                        } else {
                            settleReceipt(waits, manager, request, type, networkType)
                        }
                    }
                operation.result.addListener(settle, receiptSettleExecutor)
            }.onFailure { notQueued() }
        }

        private fun settleReceipt(
            waits: AutomaticAttachmentNetworkWaits,
            manager: WorkManager,
            request: AttachmentTransferRequest,
            type: MediaAutoDownloadType?,
            networkType: NetworkType,
        ) {
            runCatching { waits.settleReceipt(manager, request, type, networkType) }
                .onFailure { Log.w(TAG, "attachment_network_wait_unsaved") }
        }

        /** Queues an explicit request, replacing live automatic or retired work while keeping explicit work. */
        internal fun enqueueExplicit(
            context: Context,
            request: AttachmentTransferRequest,
            work: OneTimeWorkRequest,
            intentStore: AttachmentDownloadIntentStore,
            lookup: (WorkManager, String) -> ListenableFuture<List<WorkInfo>> = { manager, name ->
                manager.getWorkInfosForUniqueWork(name)
            },
            attempt: Int = 0,
            fence: ExplicitEnqueueFence = explicitFence,
            lease: ExplicitEnqueueFence.Lease? = null,
        ) {
            val name = attachmentDownloadWorkName(request)
            val held = (if (attempt == 0) fence.tryAcquire(name) else lease) ?: return
            runCatching {
                val manager = WorkManager.getInstance(context)
                val probe = lookup(manager, name)
                probe.addListener(
                    {
                        val outcome = runCatching { probe.get() }
                        val infos = outcome.getOrNull()
                        when {
                            infos != null ->
                                fence.runIfCurrent(held) {
                                    settleExplicit(manager, name, request, work, intentStore, infos) {
                                        fence.release(held)
                                    }
                                }
                            attempt < EXPLICIT_LOOKUP_RETRIES ->
                                if (fence.isCurrent(held)) {
                                    val next = attempt + 1
                                    enqueueExplicit(context, request, work, intentStore, lookup, next, fence, held)
                                }
                            else -> {
                                val type = outcome.exceptionOrNull()?.javaClass?.simpleName
                                Log.w(TAG, "attachment_download_lookup_failed type=$type")
                                fence.release(held)
                            }
                        }
                    },
                    Executor { task -> task.run() },
                )
            }.onFailure {
                Log.w(TAG, "attachment_download_enqueue_failed")
                fence.release(held)
            }
        }

        private fun settleExplicit(
            manager: WorkManager,
            name: String,
            request: AttachmentTransferRequest,
            work: OneTimeWorkRequest,
            intentStore: AttachmentDownloadIntentStore,
            infos: List<WorkInfo>,
            onSettled: () -> Unit,
        ) {
            val automaticTag = attachmentAutomaticAccountTag(request.accountRef)
            val replaceable =
                infos.any { info -> !info.state.isFinished && (automaticTag in info.tags || RETIRED_TAG in info.tags) }
            val operation =
                if (intentStore.isInteractive(request)) {
                    val policy = if (replaceable) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
                    runCatching { manager.enqueueUniqueWork(name, policy, work) }
                        .onFailure { Log.w(TAG, "attachment_download_enqueue_failed") }
                        .getOrNull()
                } else {
                    null
                }
            if (operation == null) {
                onSettled()
            } else {
                operation.result.addListener({ onSettled() }, Executor { task -> task.run() })
            }
        }

        /** Revokes one attachment's durable transfer, clearing interactive intent before retiring work. */
        internal fun cancelForRequest(
            context: Context,
            request: AttachmentTransferRequest,
        ) {
            val appContext = context.applicationContext
            attachmentIntentStore(appContext).apply {
                suppressAutomatic(request)
                setInteractive(request, interactive = false)
                resetTransientRetry(request)
            }
            retireWork(appContext, request)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                AttachmentUserInitiatedDownloads.cancel(appContext, request)
            }
        }

        internal suspend fun cancelQueuedAutomatic(
            context: Context,
            accountRef: String,
        ): Int {
            val appContext = context.applicationContext
            val manager = WorkManager.getInstance(appContext)
            val intentStore = attachmentIntentStore(appContext)
            val queued =
                withContext(Dispatchers.IO) {
                    manager.getWorkInfosByTag(attachmentAutomaticAccountTag(accountRef)).get()
                }.filter { info ->
                    shouldCancelQueuedAutomaticWork(
                        state = info.state,
                        hasInteractiveIntent = intentStore.containsInteractiveTag(info.tags),
                    )
                }
            queued.forEach { manager.cancelWorkById(it.id) }
            return queued.size
        }
    }
}

private fun isAutomaticBlocked(
    intentStore: AttachmentDownloadIntentStore,
    request: AttachmentTransferRequest,
    priority: AttachmentDownloadPriority,
): Boolean =
    priority == AttachmentDownloadPriority.Automatic &&
        (intentStore.isAutomaticPaused(request.accountRef) || intentStore.isAutomaticSuppressed(request))

private fun AttachmentDownloadIntentStore.priorityFor(request: AttachmentTransferRequest): AttachmentDownloadPriority =
    if (isInteractive(request)) AttachmentDownloadPriority.Interactive else AttachmentDownloadPriority.Automatic
