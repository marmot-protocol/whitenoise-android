package dev.ipf.whitenoise.android.state

import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException

/** Explicit work can attempt promotion on Android 12+ only while an app activity is started. */
internal fun shouldPromoteAttachmentWorker(
    priority: AttachmentDownloadPriority,
    hasStartedActivity: Boolean,
    sdkInt: Int,
): Boolean {
    val canStart = sdkInt < Build.VERSION_CODES.S || hasStartedActivity
    return priority == AttachmentDownloadPriority.Interactive && canStart
}

/** Records a card only after WorkManager completes promotion. Denial leaves the durable worker running normally. */
internal suspend fun AttachmentTransferLedger.admitPromotedWorker(
    jobId: Int,
    attempt: Int,
    promote: suspend () -> Unit,
): AttachmentTransferToken? {
    try {
        promote()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IllegalStateException) {
        Log.w("AttachmentDownloadWork", "attachment_foreground_unavailable type=${failure.javaClass.simpleName}")
        return null
    }
    return begin(jobId, AttachmentTransferOwner.WorkManager, attempt)
}
