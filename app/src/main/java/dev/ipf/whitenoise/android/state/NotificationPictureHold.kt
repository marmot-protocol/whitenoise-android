package dev.ipf.whitenoise.android.state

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
        val pictures = ChatPictures(this, update.accountRef, update.groupIdHex)
        notificationAvatarCoordinator.preWarm(update, engineMuted, senderStored) { !pictures.isWithheld() }
    } else {
        PreWarmedNotificationAvatars(null, null)
    }

/** MDK's current row for [update]'s chat, or null unless it lets the chat's pictures be requested. */
private suspend fun WhiteNoiseAppState.pictureRow(update: NotificationUpdateFfi): ChatListRowFfi? {
    val row =
        runCatchingCancellable {
            marmotIo(MarmotTraceSection.CHAT_ROW_READ) { chatListRow(update.accountRef, update.groupIdHex) }
        }.getOrNull()
    return row?.takeUnless { it.withholdsPictures }
}

/**
 * Whether a picture for a card of [update]'s chat may be requested now: no lock covers it, and no record in the app
 * says that the user is not in the chat any more. A card can belong to an account whose chat list is not loaded, so a
 * chat the app does not know is no reason against it. MDK's own row was read first.
 */
internal fun WhiteNoiseAppState.mayRequestNotificationPicture(update: NotificationUpdateFfi): Boolean =
    notificationRemoteAvatarFetchAllowed() &&
        !ChatPictures(this, update.accountRef, update.groupIdHex).isWithheld()
