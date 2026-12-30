package dev.ipf.whitenoise.android.state

import android.content.Context
import android.util.Log
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

private const val PUSH_MEDIA_SHARE_MS = 3_000L
private const val RECEIPT_PERMISSION_WINDOW_MS = 120_000L
private const val MAX_RECEIPT_WAITERS = 64
private const val MAX_STORAGE_RESERVE = 500L * 1024 * 1024
private const val STORAGE_RESERVE_DIVISOR = 10

/**
 * Owns only the short path from receipt to ordinary attachment acquisition. WorkManager keeps
 * ownership of durable retries. Neither stopping a job nor timing out a push cancels the transfer.
 */
internal class ReceiptAttachmentDownloads(
    private val scope: CoroutineScope,
) {
    private val jobs = ConcurrentHashMap<AttachmentTransferRequest, Job>()

    private val lookups = ConcurrentHashMap.newKeySet<Job>()

    /** Register before dispatch so a push drain sees even a lookup that has not started running yet. */
    fun scheduleLookup(
        owner: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        lookup: suspend () -> Unit,
    ) {
        val job = owner.launch(dispatcher, start = CoroutineStart.LAZY) { lookup() }
        lookups.add(job)
        job.invokeOnCompletion { lookups.remove(job) }
        job.start()
    }

    /** At most one watcher per slot. Overflow retains its already queued durable fallback. */
    fun start(
        request: AttachmentTransferRequest,
        acquire: suspend () -> Unit,
    ) {
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                runCatchingCancellable { acquire() }.onFailure { failure ->
                    if (failure !is Exception) throw failure
                    Log.i("DMAttachmentReceipt", "attachment_receipt_deferred type=${failure.javaClass.simpleName}")
                }
            }
        val registered =
            synchronized(jobs) {
                jobs.size < MAX_RECEIPT_WAITERS && jobs.putIfAbsent(request, job) == null
            }
        if (registered) {
            job.invokeOnCompletion { jobs.remove(request, job) }
            job.start()
        } else {
            job.cancel()
        }
    }

    /** Share the existing push lease across the whole batch, never one timeout per item. */
    suspend fun awaitPushShare() {
        withTimeoutOrNull(PUSH_MEDIA_SHARE_MS) {
            lookups.toTypedArray().asList().joinAll()
            jobs.values
                .toTypedArray()
                .asList()
                .joinAll()
        }
    }

    /** A retired account or runtime must not wake an old permission waiter. */
    fun cancelAll() {
        // Notification lookups belong to their own scope and can target another signed-in account.
        val pending = synchronized(jobs) { jobs.values.toList().also { jobs.clear() } }
        pending.forEach { it.cancel() }
    }
}

/** Like WorkManager's storage constraint, fail closed when low space is reported or cannot be checked. */
private fun Context.storagePermitsReceipt(): Boolean =
    runCatching {
        val directory = filesDir
        receiptStorageAvailable(directory.totalSpace, directory.usableSpace)
    }.getOrDefault(false)

/** Keep a tenth of the volume free, capped at 500 MiB, in addition to native transfer limits. */
internal fun receiptStorageAvailable(
    total: Long,
    usable: Long,
): Boolean = total > 0L && usable > minOf(total / STORAGE_RESERVE_DIVISOR, MAX_STORAGE_RESERVE)

/** Follow the native approval rather than waiting out job backoff if it arrives after the notification. */
internal fun WhiteNoiseAppState.startReceiptDownload(slot: IncomingAttachment) {
    val request = slot.request
    val account = request.accountRef
    val generation = runtimeGeneration
    if (automaticAttachmentDownloadSuppressed(request)) return
    if (automaticAttachmentPolicy(account).hold(slot.type) != null) return
    downloads.receiptDownloads.start(request) {
        val permission = attachmentPermissionRefresh.permissions
        val admitted =
            withTimeoutOrNull(RECEIPT_PERMISSION_WINDOW_MS) {
                permission.appliedStateFlow(account).first { applied ->
                    applied.allows(slot.type) && automaticAttachmentPolicy(account).hold(slot.type) == null
                }
            }
        if (admitted == null || !withContext(Dispatchers.IO) { appContext.storagePermitsReceipt() }) return@start
        if (runtimeGeneration == generation && !automaticAttachmentDownloadSuppressed(request)) {
            // Re-resolve the source and recheck sender, trust, policy and native permission just like the worker.
            downloadAttachmentForDurableWork(request, AttachmentDownloadPriority.Automatic)
        }
    }
}

/** Cancel can land while the authoritative source or its native permission is being resolved. */
internal fun WhiteNoiseAppState.checkedDownloadPriority(
    priority: AttachmentDownloadPriority,
    request: AttachmentTransferRequest,
): AttachmentDownloadPriority {
    if (priority == AttachmentDownloadPriority.Automatic &&
        (automaticAttachmentDownloadSuppressed(request) || isAutomaticDownloadPausedForAccount(request.accountRef))
    ) {
        throw CancellationException("Automatic attachment cancelled")
    }
    return priority
}

/**
 * Recover a narrowed wait on startup or renewed approval (including Doze maintenance). Check the durable
 * owner before using a sealed record. Repeated stops still belong to WorkManager's interruption backoff.
 */
internal fun WhiteNoiseAppState.resumeWaitingReceipts(accounts: List<String>) {
    val generation = runtimeGeneration
    if (accounts.isEmpty()) return
    mutationsScope.launch {
        val candidates =
            withContext(Dispatchers.IO) {
                runCatching {
                    val waits = AutomaticAttachmentNetworkWaits.get(appContext).waitingFor(accounts.toSet())
                    waits.groupBy { it.request.accountRef }.flatMap { (account, records) ->
                        val tags =
                            WorkManager
                                .getInstance(appContext)
                                .getWorkInfosByTag(attachmentAutomaticAccountTag(account))
                                .get()
                                .filter { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount <= 1 }
                                .flatMapTo(mutableSetOf()) { it.tags }
                        records.filter { attachmentIdentityTag(it.request) in tags }
                    }
                }.getOrDefault(emptyList())
            }
        if (generation == runtimeGeneration) {
            candidates.forEach { wait ->
                if (automaticAttachmentPolicy(wait.request.accountRef).hold(wait.type) == null) {
                    startReceiptDownload(IncomingAttachment(wait.request, wait.type))
                }
            }
        }
    }
}
