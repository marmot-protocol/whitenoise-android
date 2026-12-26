package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.whitenoise.android.core.withholdsPictures

/**
 * The group whose own picture a card for [update] may load, or null while that chat withholds its pictures (#6279).
 * MDK's row decides. Its details only name the picture, because they leave a leave request out: they call a user whose
 * leave waits a member, and a last admin whose leave is held back someone who left.
 */
internal suspend fun WhiteNoiseAppState.notificationPictureGroup(update: NotificationUpdateFfi): AppGroupRecordFfi? {
    val row = pictureRow(update) ?: return null
    val details = runCatchingCancellable { marmotIo { groupDetails(update.accountRef, update.groupIdHex) } }.getOrNull()
    return details?.group?.withLeaveOf(row)
}

/**
 * Warms the pictures of a posted card like [NotificationAvatarCoordinator.preWarm], and names none while the chat
 * withholds its pictures (#6279): a message can still arrive for a chat the user is no longer in. MDK's row is read
 * first, and a row that cannot be read counts as withheld, so the card keeps what it drew. A download that had to wait
 * asks again when its turn comes.
 */
internal suspend fun WhiteNoiseAppState.preWarmNotificationPictures(
    update: NotificationUpdateFfi,
    engineMuted: Boolean,
    senderStored: Boolean,
): PreWarmedNotificationAvatars =
    if (pictureRow(update) != null) {
        notificationAvatarCoordinator.preWarm(update, engineMuted, senderStored, notificationPicturePermission(update))
    } else {
        PreWarmedNotificationAvatars(null, null)
    }

/** MDK's current row for [update]'s chat, or null unless it lets the chat's pictures be requested. */
internal suspend fun WhiteNoiseAppState.pictureRow(update: NotificationUpdateFfi): ChatListRowFfi? {
    val row =
        runCatchingCancellable {
            marmotIo(MarmotTraceSection.CHAT_ROW_READ) { chatListRow(update.accountRef, update.groupIdHex) }
        }.getOrNull()
    return row?.takeUnless { it.withholdsPictures }
}

/**
 * Captures the page at registration so a departure it heard before closing still vetoes the download. A newer
 * page, the chat list and the locks can veto it too. The loaders check again on their workers after admission.
 */
internal fun WhiteNoiseAppState.notificationPicturePermission(
    update: NotificationUpdateFfi,
    checkUrl: Boolean = true,
): () -> Boolean {
    val account = update.accountRef
    val group = update.groupIdHex
    val original = ChatPictures(this, account, group, conversationControllers.newestMatching(account, group))
    return {
        notificationRemoteAvatarFetchAllowed() &&
            (!checkUrl || notificationRowAllowsPictures(update)) &&
            !original.isWithheld() &&
            conversationControllers.newestMatching(account, group)?.withholdsPictures != true &&
            notificationRemoteAvatarFetchAllowed()
    }
}

/**
 * The main thread only registers a caller. URL workers recheck MDK after they acquire the network permit.
 * Encrypted group downloads use [pictureRow] inside the transfer instead, so the read stays on the short IO lane.
 */
private fun WhiteNoiseAppState.notificationRowAllowsPictures(update: NotificationUpdateFfi): Boolean {
    if (Looper.myLooper() == Looper.getMainLooper()) return true
    val runtime = marmotOrNull() ?: return false
    val row = runCatching { runtime.chatListRow(update.accountRef, update.groupIdHex) }.getOrNull()
    return row != null && !row.withholdsPictures && marmotOrNull() === runtime
}
