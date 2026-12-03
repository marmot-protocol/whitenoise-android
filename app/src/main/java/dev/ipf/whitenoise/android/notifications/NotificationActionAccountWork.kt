package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.SharedPreferences
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dev.ipf.whitenoise.android.state.AccountResidueMatch
import dev.ipf.whitenoise.android.state.attachmentIdentityDigest
import java.util.UUID

private const val ACCOUNT_TAG_PREFIX = "notification_action_account_"
private const val RECORD_OWNER_PREFIX = "owner_"

/** Tags one account's queued reply, reaction and mark-read work; the digest keeps the account label out of the tag. */
internal fun notificationActionAccountTag(account: String) = ACCOUNT_TAG_PREFIX + attachmentIdentityDigest(account)

/** The account digest in this action's tags; null for work queued before actions carried one. */
internal val ListenableWorker.actionOwner: String?
    get() = tags.firstOrNull { it.startsWith(ACCOUNT_TAG_PREFIX) }?.removePrefix(ACCOUNT_TAG_PREFIX)

/** Records [owner], an account digest, beside the action record [key]; ownerless writes leave it unset. */
internal fun SharedPreferences.Editor.putRecordOwner(
    key: String,
    owner: String?,
): SharedPreferences.Editor = if (owner == null) this else putString(RECORD_OWNER_PREFIX + key, owner)

internal fun SharedPreferences.Editor.removeRecordOwner(key: String) = remove(RECORD_OWNER_PREFIX + key)

/** True when the action record [key] has an owner among these stored entries. */
internal fun Map<String, *>.isOwned(key: String) = RECORD_OWNER_PREFIX + key in this

/** The action record keys in [stored] whose owner is an account [match] accepts. */
internal fun ownedRecordKeys(
    stored: Map<String, *>,
    match: AccountResidueMatch,
): List<String> =
    stored.mapNotNull { (key, owner) ->
        key.removePrefix(RECORD_OWNER_PREFIX).takeIf { it != key && owner is String && match.labelToken(owner) }
    }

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
