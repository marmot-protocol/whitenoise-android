package dev.ipf.whitenoise.android.state

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.work.Data
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "DMAttachmentJob"
private const val JOB_NAMESPACE = "attachment_download_v1"
private const val CHANNEL_ID = "attachment_download_v2"

/** The channel earlier builds created, whose badge and sound settings Android keeps on an upgraded install. */
private const val LEGACY_CHANNEL_ID = "attachment_download_v1"
private const val KEY_IDENTITY = "identity"
private const val KEY_ACCOUNT = "account_ref"
private const val KEY_GROUP = "group_id_hex"
private const val KEY_MESSAGE = "message_id_hex"
private const val KEY_INDEX = "attachment_index"
private const val KEY_SOURCE = "source_message_id_hex"

/** Wakes the installer handoff when a JobScheduler transfer finishes without WorkManager state. */
internal object AttachmentDownloadJobEvents {
    private val mutableRevision = MutableStateFlow(0L)
    val revision = mutableRevision.asStateFlow()

    fun changed() {
        mutableRevision.update { it + 1 }
    }
}

/** Encodes only MDK's lookup identity in JobScheduler's persisted extras. */
internal fun attachmentJobExtras(request: AttachmentTransferRequest): PersistableBundle =
    PersistableBundle().apply {
        putString(KEY_IDENTITY, attachmentDownloadWorkName(request))
        putString(KEY_ACCOUNT, request.accountRef)
        putString(KEY_GROUP, request.groupIdHex)
        putString(KEY_MESSAGE, request.messageIdHex)
        putInt(KEY_INDEX, request.attachmentIndex)
        request.sourceMessageIdHex?.let { putString(KEY_SOURCE, it) }
    }

/** Reuses the WorkManager decoder so both schedulers reject the same malformed identity. */
internal fun decodeAttachmentJobExtras(extras: PersistableBundle): AttachmentTransferRequest? =
    AttachmentDownloadWorkData
        .decode(
            Data
                .Builder()
                .putString(KEY_ACCOUNT, extras.getString(KEY_ACCOUNT))
                .putString(KEY_GROUP, extras.getString(KEY_GROUP))
                .putString(KEY_MESSAGE, extras.getString(KEY_MESSAGE))
                .putInt(KEY_INDEX, extras.getInt(KEY_INDEX, -1))
                .putString(KEY_SOURCE, extras.getString(KEY_SOURCE))
                .build(),
        )?.takeIf { attachmentDownloadWorkName(it) == extras.getString(KEY_IDENTITY) }

/** A stable private ID; JobScheduler's namespace separates it from WorkManager IDs. */
internal fun attachmentJobId(request: AttachmentTransferRequest): Int =
    attachmentDownloadWorkName(request)
        .takeLast(DIGEST_PREFIX_HEX_LENGTH)
        .toLong(RADIX_HEX)
        .toInt() and Int.MAX_VALUE

@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
internal object AttachmentUserInitiatedDownloads {
    /** Schedules a visible user tap without App Standby job quota; failures use the worker fallback. */
    fun schedule(
        context: Context,
        request: AttachmentTransferRequest,
    ): Boolean =
        runCatching {
            val scheduler = scheduler(context) ?: return false
            val id = attachmentJobId(request)
            val existing = scheduler.getPendingJob(id)
            if (existing != null) {
                return existing.extras.getString(KEY_IDENTITY) == attachmentDownloadWorkName(request)
            }
            val job =
                JobInfo
                    .Builder(id, ComponentName(context, AttachmentUserInitiatedDownloadService::class.java))
                    .setUserInitiated(true)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setRequiresStorageNotLow(true)
                    .setExtras(attachmentJobExtras(request))
                    .build()
            scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
        }.getOrElse {
            Log.w(TAG, "attachment_user_job_schedule_failed")
            false
        }

    /** Stops a user transfer after its durable intent is revoked. */
    fun cancel(
        context: Context,
        request: AttachmentTransferRequest,
    ) {
        runCatching {
            val owner = scheduler(context) ?: return@runCatching
            val id = attachmentJobId(request)
            val pending = owner.getPendingJob(id)
            if (pending == null || pending.extras.getString(KEY_IDENTITY) == attachmentDownloadWorkName(request)) {
                owner.cancel(id)
            }
        }.onFailure { Log.w(TAG, "attachment_user_job_cancel_failed") }
        AttachmentDownloadJobEvents.changed()
    }

    /** Every transfer this app holds as a pending user-initiated job. */
    fun pendingRequests(context: Context): List<AttachmentTransferRequest> =
        scheduler(context)?.allPendingJobs.orEmpty().mapNotNull { decodeAttachmentJobExtras(it.extras) }

    private fun scheduler(context: Context): JobScheduler? {
        val systemScheduler = context.getSystemService(JobScheduler::class.java)
        return systemScheduler?.forNamespace(JOB_NAMESPACE)
    }
}

/**
 * Returns the id of the transfer channel to post on, creating the silent, badge-free one if it does not exist.
 *
 * Android keeps an existing channel's settings, so an upgraded install would otherwise keep the earlier channel's
 * badge and sound. The earlier channel is therefore replaced, unless the user blocked it: turning the transfer
 * card off stays honored instead of being undone by the new id.
 */
internal fun ensureAttachmentDownloadChannel(context: Context): String {
    val manager = context.getSystemService(NotificationManager::class.java)
    val legacy = manager.getNotificationChannel(LEGACY_CHANNEL_ID)
    if (legacy != null && legacy.importance == NotificationManager.IMPORTANCE_NONE) return LEGACY_CHANNEL_ID
    manager.createNotificationChannel(
        NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.media_downloading),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
        },
    )
    if (legacy != null) manager.deleteNotificationChannel(LEGACY_CHANNEL_ID)
    return CHANNEL_ID
}

/**
 * The notification for one transfer, which contains no conversation, attachment, account, or file metadata.
 *
 * It is quiet by construction. A progress update never alerts again; when [progressPercent] is provided (0..100) it
 * renders a determinate bar from MDK's real body progress, falling back to an indeterminate bar otherwise, and Android
 * may hold back a transfer that finishes within its foreground-service grace period.
 */
internal fun attachmentDownloadNotification(
    context: Context,
    progressPercent: Int? = null,
): Notification =
    Notification
        .Builder(context, ensureAttachmentDownloadChannel(context))
        .setSmallIcon(R.drawable.ic_stat_whitenoise)
        .setContentTitle(context.getString(R.string.media_downloading))
        .setContentText(context.getString(R.string.media_attachment))
        .setCategory(Notification.CATEGORY_PROGRESS)
        .apply {
            if (progressPercent != null) {
                setProgress(PROGRESS_MAX_PERCENT, progressPercent.coerceIn(0, PROGRESS_MAX_PERCENT), false)
            } else {
                setProgress(0, 0, true)
            }
        }.setGroup(ATTACHMENT_TRANSFER_GROUP)
        .setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setLocalOnly(true)
        .apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_DEFERRED)
            }
        }.build()

/** Result of one user-initiated download attempt before the service commits durable scheduler state. */
internal sealed interface UserInitiatedDownloadOutcome {
    /** The attachment was retained locally. */
    data object Completed : UserInitiatedDownloadOutcome

    /** Interactive intent was already revoked before the transfer started, so no fetch ran. */
    data object Skipped : UserInitiatedDownloadOutcome

    /** The transfer ended terminally without retaining the attachment (or its shared fetch was cancelled). */
    data object Failed : UserInitiatedDownloadOutcome

    /** The transfer threw [failure]; retry eligibility is decided against live durable state on completion. */
    data class Failure(
        val failure: Throwable,
    ) : UserInitiatedDownloadOutcome
}

/**
 * Runs one user-initiated download so every native failure still finishes the job, logging only the exception
 * type and MDK's terminal state. Cancellation is rethrown so the job's run can stop.
 */
@Suppress("TooGenericExceptionCaught") // This JobService boundary must finish jobs for all native failures.
internal suspend fun runUserInitiatedAttachmentDownload(
    download: suspend () -> UserInitiatedDownloadOutcome,
): UserInitiatedDownloadOutcome =
    try {
        download()
    } catch (cancel: CancellationException) {
        Log.w(TAG, "attachment_user_job_cancelled type=${cancel.javaClass.simpleName}")
        throw cancel
    } catch (failure: Throwable) {
        // Exception class and MDK's terminal transfer state are safe to log, while attachment
        // identity, URLs and decrypted metadata are deliberately excluded from logcat.
        val state = failure.terminalStateLogSuffix()
        Log.w(TAG, "attachment_user_job_failed type=${failure.javaClass.simpleName}$state")
        UserInitiatedDownloadOutcome.Failure(failure)
    }

/** Pairs the interactive generation captured when a job started with its attempt outcome. */
internal data class UserInitiatedDownloadRunResult(
    val startedGeneration: Long?,
    val outcome: UserInitiatedDownloadOutcome,
)

/** Atomic settlement returned when a user-initiated download run finishes. */
internal data class UserInitiatedSettlement(
    val wantsReschedule: Boolean,
    val ledgerOutcome: AttachmentTransferOutcome,
)

/**
 * Atomically commits durable interactive intent, transient retry budget, and transfer-ledger outcome for one
 * finished user-initiated job run, returning the settlement decision for Android's [JobScheduler].
 *
 * Mirrors [AttachmentDownloadWorker]'s bounded transient retry policy: one retryable failure while the same
 * interactive generation is still live spends the persisted retry budget, keeps interactive intent active,
 * records a retrying ledger outcome, and requests rescheduling. Terminal failures, exhausted retry budgets,
 * revoked intent, and completed transfers clear interactive intent, restore the retry budget for a later
 * deliberate tap, and finish without rescheduling.
 */
internal fun finishUserInitiatedAttachmentDownload(
    store: AttachmentDownloadIntentStore,
    transfers: UserInitiatedTransfers,
    token: AttachmentTransferToken,
    request: AttachmentTransferRequest,
    runResult: UserInitiatedDownloadRunResult,
): UserInitiatedSettlement {
    val settlement =
        store.settleUserInitiatedRun(
            request = request,
            startedGeneration = runResult.startedGeneration,
            outcome = runResult.outcome,
        )
    transfers.finished(token, settlement.ledgerOutcome)
    return settlement
}

/** Runs an explicit attachment fetch through Android's user-initiated transfer job. */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class AttachmentUserInitiatedDownloadService internal constructor(
    private val scope: CoroutineScope,
    private val performDownloadOverride: PerformDurableAttachmentDownload?,
    private val postNotificationOverride: ((JobParameters, Int, Notification, Int) -> Unit)?,
    private val finishJobOverride: ((JobParameters, Boolean) -> Unit)?,
    private val rescheduleRearmedOverride: ((AttachmentTransferRequest) -> Unit)? = null,
) : JobService() {
    /** Android platform entry point for user-initiated attachment transfers. */
    constructor() : this(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        performDownloadOverride = null,
        postNotificationOverride = null,
        finishJobOverride = null,
        rescheduleRearmedOverride = null,
    )

    private val runs = AttachmentDownloadJobRuns(scope)
    private val transfers = UserInitiatedTransfers { AttachmentTransfers.ledger }

    /** Posts the quiet transfer card for the job, then runs its explicit download until the job finishes or stops. */
    override fun onStartJob(params: JobParameters): Boolean {
        val request = decodeAttachmentJobExtras(params.extras)
        if (request == null) {
            Log.w(TAG, "attachment_user_job_invalid_identity")
            return false
        }
        Log.i(TAG, "attachment_user_job_started")
        val token = transfers.began(params.jobId)
        postTransferNotification(params, attachmentDownloadNotification(this))
        var startedGeneration: Long? = null
        runs.start(
            jobId = params.jobId,
            download = {
                val generation = attachmentIntentStore(applicationContext).captureInteractiveGeneration(request)
                startedGeneration = generation
                UserInitiatedDownloadRunResult(generation, runDownload(request, params, generation))
            },
            onCancelledFetch = {
                UserInitiatedDownloadRunResult(startedGeneration, UserInitiatedDownloadOutcome.Failed)
            },
            onFinished = { runResult ->
                finishRun(request, params, token, runResult)
            },
        )
        return true
    }

    /** Commits durable state, finishes the Android job, and re-schedules if a fresh tap raced completion. */
    private fun finishRun(
        request: AttachmentTransferRequest,
        params: JobParameters,
        token: AttachmentTransferToken,
        runResult: UserInitiatedDownloadRunResult,
    ) {
        val store = attachmentIntentStore(applicationContext)
        val settlement =
            finishUserInitiatedAttachmentDownload(
                store = store,
                transfers = transfers,
                token = token,
                request = request,
                runResult = runResult,
            )
        AttachmentDownloadJobEvents.changed()
        completeJob(params, settlement.wantsReschedule)
        if (!settlement.wantsReschedule && store.isInteractive(request)) {
            rescheduleRearmed(request, store)
        }
    }

    /** Downloads the request while the reader still wants it, updating the quiet notification with real progress. */
    private suspend fun runDownload(
        request: AttachmentTransferRequest,
        params: JobParameters,
        startedGeneration: Long?,
    ): UserInitiatedDownloadOutcome =
        runUserInitiatedAttachmentDownload {
            if (startedGeneration == null) {
                UserInitiatedDownloadOutcome.Skipped
            } else {
                val retained = downloadInteractiveAttachment(request, params)
                if (retained) {
                    UserInitiatedDownloadOutcome.Completed
                } else {
                    Log.w(TAG, "attachment_user_job_not_retained")
                    UserInitiatedDownloadOutcome.Failed
                }
            }
        }

    /** Runs the injected download or, in production, starts the runtime and tracks live native byte progress. */
    private suspend fun downloadInteractiveAttachment(
        request: AttachmentTransferRequest,
        params: JobParameters,
    ): Boolean {
        val app = application as WhiteNoiseApplication
        val override = performDownloadOverride
        if (override != null) return override(app, request, AttachmentDownloadPriority.Interactive)
        withContext(Dispatchers.Main.immediate) {
            app.appState.ensureNotificationRuntimeStarted()
        }
        return coroutineScope {
            val progressJob =
                launch {
                    app.appState
                        .nativeProgress(request)
                        .map { progress ->
                            progress?.fraction?.let { fraction ->
                                (fraction * PROGRESS_MAX_PERCENT).toInt().coerceIn(0, PROGRESS_MAX_PERCENT)
                            }
                        }.distinctUntilChanged()
                        .collect { percent ->
                            postTransferNotification(
                                params,
                                attachmentDownloadNotification(
                                    this@AttachmentUserInitiatedDownloadService,
                                    percent,
                                ),
                            )
                        }
                }
            try {
                app.appState.downloadAttachmentForDurableWork(
                    request,
                    AttachmentDownloadPriority.Interactive,
                )
            } finally {
                progressJob.cancel()
            }
        }
    }

    /** Publishes the job's transfer notification through Android's [JobService] API or the test hook. */
    private fun postTransferNotification(
        params: JobParameters,
        notification: Notification,
    ) {
        val override = postNotificationOverride
        if (override != null) {
            override(params, params.jobId, notification, JOB_END_NOTIFICATION_POLICY_REMOVE)
        } else {
            setNotification(params, params.jobId, notification, JOB_END_NOTIFICATION_POLICY_REMOVE)
        }
    }

    /** Signals Android's [JobScheduler] (or the test hook) whether this job wants rescheduling. */
    private fun completeJob(
        params: JobParameters,
        wantsReschedule: Boolean,
    ) {
        val override = finishJobOverride
        if (override != null) {
            override(params, wantsReschedule)
        } else {
            jobFinished(params, wantsReschedule)
        }
    }

    /** Re-schedules a fresh interactive tap that raced in between settlement and [jobFinished]. */
    private fun rescheduleRearmed(
        request: AttachmentTransferRequest,
        store: AttachmentDownloadIntentStore,
    ) {
        val override = rescheduleRearmedOverride
        if (override != null) {
            override(request)
            return
        }
        val appContext = applicationContext
        if (AttachmentUserInitiatedDownloads.schedule(appContext, request)) {
            if (!store.isInteractive(request)) {
                AttachmentUserInitiatedDownloads.cancel(appContext, request)
            }
            return
        }
        val work = AttachmentDownloadWorker.buildRequest(request, AttachmentDownloadPriority.Interactive)
        AttachmentDownloadWorker.enqueueExplicit(appContext, request, work, store)
    }

    /** Ends the job's run as stopped and keeps retry ownership with the scheduler when the reader still wants it. */
    override fun onStopJob(params: JobParameters): Boolean {
        Log.w(TAG, "attachment_user_job_stopped reason=${params.stopReason}")
        runs.stop(params.jobId)
        transfers.stopped(params.jobId)
        AttachmentDownloadJobEvents.changed()
        return decodeAttachmentJobExtras(params.extras)?.let { request ->
            attachmentIntentStore(applicationContext).isInteractive(request)
        } == true
    }

    /** Cancels the service's work and releases every transfer it still counted, so no card count outlives it. */
    override fun onDestroy() {
        scope.cancel()
        transfers.stoppedAll()
        super.onDestroy()
    }
}

private const val DIGEST_PREFIX_HEX_LENGTH = 8
private const val RADIX_HEX = 16
private const val PROGRESS_MAX_PERCENT = 100
