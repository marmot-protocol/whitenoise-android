package dev.ipf.whitenoise.android.notifications

import android.content.Context
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dev.ipf.whitenoise.android.state.attachmentIdentityDigest
import java.util.UUID

private const val ACCOUNT_TAG_PREFIX = "notification_action_account_"

/** Tags one account's queued reply, reaction and mark-read work; the digest keeps the account label out of the tag. */
internal fun notificationActionAccountTag(account: String) = ACCOUNT_TAG_PREFIX + attachmentIdentityDigest(account)

/**
 * Cancels the departing account's queued notification actions and forgets their retry and reply-recovery records.
 * Other accounts' actions keep running. Blocks on WorkManager, so call it off the main thread.
 */
internal fun cancelAccountNotificationActions(
    context: Context,
    accountRef: String,
) {
    val appContext = context.applicationContext
    val manager = WorkManager.getInstance(appContext)
    val tag = notificationActionAccountTag(accountRef)
    manager.cancelAllWorkByTag(tag).result.get()
    val ids = manager.getWorkInfosByTag(tag).get().map(WorkInfo::id)
    if (ids.isEmpty()) return
    NotificationActionRetryStore.create(appContext).forget(ids.map(UUID::toString))
    NotificationReplyCompletionStore
        .create(appContext)
        .forget(ids.map { NotificationReplyWorker.notificationReplyCompletionKey(it) })
}
