package dev.ipf.whitenoise.android.media

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.conversation.media.sweepAgedSharedMedia
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

internal const val SHARED_CLEANUP_TAG = "shared-file-expiry"
internal const val KEY_SHARED_CLEANUP_WAKE_MS = "wake_ms"
private const val BUCKET_MS = 60_000L

/** Rounds a share's reader deadline up to the next minute bucket so nearby shares coalesce. */
internal fun sharedFileCleanupWakeBucket(writtenAt: Long): Long {
    val expires = writtenAt + AttachmentPlaintextCache.SHARED_READER_WINDOW_MILLIS
    return (expires / BUCKET_MS + 1) * BUCKET_MS
}

/** Round up past the last reader deadline in this minute. Later shares never replace an earlier wake. */
internal suspend fun scheduleSharedFileCleanup(
    context: Context,
    writtenAt: Long = System.currentTimeMillis(),
) {
    val now = System.currentTimeMillis()
    val wake = sharedFileCleanupWakeBucket(writtenAt)
    val request =
        OneTimeWorkRequestBuilder<SharedFileCleanupWorker>()
            .setInitialDelay((wake - now).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(KEY_SHARED_CLEANUP_WAKE_MS to wake))
            .addTag(SHARED_CLEANUP_TAG)
            .build()
    WorkManager
        .getInstance(context.applicationContext)
        .enqueueUniqueWork("$SHARED_CLEANUP_TAG-$wake", ExistingWorkPolicy.KEEP, request)
        .await()
}

/** Expire shared files and URI grants even if no account has a disappearing-message deadline. */
class SharedFileCleanupWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    /** No native runtime, network access, message queries or account selection are required. */
    override suspend fun doWork(): Result =
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val runningWake =
                    inputData.getLong(KEY_SHARED_CLEANUP_WAKE_MS, Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }
                if (cleanSharedFiles(applicationContext, runningWake, fromWorker = true)) {
                    Result.success()
                } else {
                    Result.retry()
                }
            }.getOrElse { Result.retry() }
        }
}

/** An update can inherit files created before share expiry was scheduled independently of messages. */
internal suspend fun reconcileSharedFileExpiry(context: Context) {
    if (!cleanSharedFiles(context)) scheduleSharedFileCleanup(context)
}

/** Serialize cleanup with publishers and retry a failed grant revocation even after its file has gone. */
internal suspend fun cleanSharedFiles(
    context: Context,
    runningWake: Long? = null,
    fromWorker: Boolean = false,
): Boolean =
    sharedPlaintextMutex.withLock {
        var complete = true
        retrySharedPlaintextGrantRevocations(context) { _, _ -> complete = false }
        // A reader can touch a previously staged file after its original timer was registered.
        var earliest = Long.MAX_VALUE
        sweepAgedSharedMedia(
            context,
            onFailure = { complete = false },
            onRetained = { earliest = minOf(earliest, it) },
        )
        if (earliest != Long.MAX_VALUE) {
            val sameOrLegacyRunningBucket =
                fromWorker && (runningWake == null || sharedFileCleanupWakeBucket(earliest) == runningWake)
            if (sameOrLegacyRunningBucket) {
                // ExistingWorkPolicy.KEEP ignores re-enqueues targeting this still-RUNNING bucket, and
                // legacy workers queued before wake_ms existed cannot tell which bucket owns them.
                complete = false
            } else {
                scheduleSharedFileCleanup(context, earliest)
            }
        }
        complete
    }
