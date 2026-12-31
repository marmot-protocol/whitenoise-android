package dev.ipf.whitenoise.android.state

import android.graphics.Bitmap
import dev.ipf.marmotkit.NotificationUpdateFfi

/** When MDK selects a peer asset, a hold or failed local read must not start a parallel URL download. */
internal fun ChatListItem.selectedPicturePeer(): String? {
    if (group.pendingConfirmation || selectedAvatarAsset == null) return null
    return privatePictureContact()
}

/** Check the selected peer before looking in the public URL cache. */
internal fun ChatListItem?.selectsPictureOf(sender: String): Boolean = this?.selectedPicturePeer().equals(sender, true)

/** Only a readable selection can provide initial pixels or a local cache warmup. */
internal fun ChatListItem.storedPicturePeer(): String? {
    if (selectedAvatarAsset?.isRenderable() != true) return null
    return selectedPicturePeer()
}

/**
 * #6081: draws [sender] from the pixels the chat list decoded for MDK's stored copy when [item] is their direct chat,
 * so the first post's sender and conversation pictures match. A selected picture without decoded pixels stays blank.
 */
internal fun PreWarmedNotificationAvatars.withStoredSender(
    item: ChatListItem?,
    sender: String,
): PreWarmedNotificationAvatars {
    if (item.selectsPictureOf(sender)) {
        val stored = storedConversationBitmap?.takeIf { item?.storedPicturePeer() != null }
        return copy(senderAvatarUrl = null, senderAvatarBitmap = stored, senderSelected = true)
    }
    return this
}

/**
 * #6081: MDK's stored copy of a notification sender's picture. While [held], the sender's published address is not
 * downloaded ahead. [loader] reads the copy for a card that does not show it yet. A held selection
 * with no readable bytes keeps the placeholder.
 */
internal class StoredSenderPicture(
    val held: Boolean,
    val loader: (suspend () -> Bitmap?)?,
)

/**
 * #6081: finds MDK's stored copy of [sender]'s picture from what the first post drew, or else from the late
 * refresh's [row]. MDK names a stored picture only for a direct chat's peer, so a group's senders keep their
 * published address. A direct chat without a readable row keeps both slots off the public cache.
 */
internal fun PreWarmedNotificationAvatars.storedSenderPicture(
    row: LateRowIdentity?,
    sender: String,
    direct: Boolean,
): StoredSenderPicture {
    val stored = row?.takeIf { it.storedPeer.equals(sender, ignoreCase = true) }
    return StoredSenderPicture(
        held = senderSelected || stored != null || (direct && row == null),
        loader = stored?.storedLoader.takeUnless { senderStored },
    )
}

/**
 * #3635: reads MDK's presented chat row without network for a late refresh, returning its stored-avatar loader and
 * private-picture peer (never acquiring missing copies and dropping results while the lock screen shows).
 */
internal suspend fun WhiteNoiseAppState.storedConversationIdentity(update: NotificationUpdateFfi): LateRowIdentity? {
    val item = presentedNotificationItem(update) ?: return null
    return lateRowIdentity(update.accountRef, item)
}

/** Reuse the receiver's scoped MDK presentation for the bounded first post and the late refresh. */
internal suspend fun WhiteNoiseAppState.presentedNotificationItem(update: NotificationUpdateFfi): ChatListItem? {
    val row = presentedNotificationChatRow(update) ?: return null
    return chatListItemFromProjection(
        row.row,
        row.presentation,
        row.avatarAsset,
        activeAccountIdHex = update.accountIdHex,
    )
}
