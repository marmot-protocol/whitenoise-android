package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.whitenoise.android.core.withholdsPictures

/** The group whose own picture a card for [update] may load, or null while that chat withholds its pictures (#6279). */
internal suspend fun WhiteNoiseAppState.notificationPictureGroup(update: NotificationUpdateFfi): AppGroupRecordFfi? =
    runCatchingCancellable { marmotIo { groupDetails(update.accountRef, update.groupIdHex) }.group }
        .getOrNull()
        ?.takeUnless { it.withholdsPictures }

/**
 * Warms the pictures of a posted card like [NotificationAvatarCoordinator.preWarm], and names none while the chat
 * withholds its pictures (#6279): a message can still arrive for a chat the user has just left. MDK's row is read
 * right before the request, and a row that cannot be read counts as withheld, so the card keeps what it drew.
 */
internal suspend fun WhiteNoiseAppState.preWarmNotificationPictures(
    update: NotificationUpdateFfi,
    engineMuted: Boolean,
    senderStored: Boolean,
): PreWarmedNotificationAvatars =
    if (allowsNotificationPictures(update)) {
        notificationAvatarCoordinator.preWarm(update, engineMuted, senderStored)
    } else {
        PreWarmedNotificationAvatars(null, null)
    }

/** Whether MDK's current row for [update]'s chat lets its pictures be requested. */
private suspend fun WhiteNoiseAppState.allowsNotificationPictures(update: NotificationUpdateFfi): Boolean {
    val row =
        runCatchingCancellable {
            marmotIo(MarmotTraceSection.CHAT_ROW_READ) { chatListRow(update.accountRef, update.groupIdHex) }
        }.getOrNull()
    return row?.withholdsPictures == false
}
