package dev.ipf.whitenoise.android.state

import android.graphics.Bitmap
import dev.ipf.marmotkit.NotificationUpdateFfi

/**
 * #6081: the peer whose published picture MDK stores for this chat row, or null when MDK holds no copy now, the
 * group owns the picture, or the invite is still pending. Notifications then show the same stored picture as the
 * chat and contact the peer's picture host only if the stored copy cannot be read. A picture on hold for policy is
 * not stored, so its published address still applies until marmot-protocol/mdk#4888 is settled.
 */
internal fun ChatListItem.storedPicturePeer(): String? =
    privatePictureContact()?.takeIf {
        !group.pendingConfirmation && selectedAvatarAsset?.isRenderable() == true
    }

/**
 * #6081: draws [sender] from the pixels the chat list decoded for MDK's stored copy when [item] is their direct chat,
 * so the first post's sender and conversation pictures match. Without those pixels the snapshot is unchanged.
 */
internal fun PreWarmedNotificationAvatars.withStoredSender(
    item: ChatListItem?,
    sender: String,
): PreWarmedNotificationAvatars =
    storedConversationBitmap
        ?.takeIf { item?.storedPicturePeer().equals(sender, ignoreCase = true) }
        ?.let { copy(senderAvatarBitmap = it, senderStored = true) }
        ?: this

/**
 * #6081: MDK's stored copy of a notification sender's picture. While [held], the sender's published address is not
 * downloaded ahead. [loader] reads the copy for a card that does not show it yet, and if that read fails, the late
 * refresh may still load the published address.
 */
internal class StoredSenderPicture(
    val held: Boolean,
    val loader: (suspend () -> Bitmap?)?,
)

/**
 * #6081: finds MDK's stored copy of [sender]'s picture from what the first post drew, or else from the late
 * refresh's [row]. MDK names a stored picture only for a direct chat's peer, so a group's senders keep their
 * published address.
 */
internal fun PreWarmedNotificationAvatars.storedSenderPicture(
    row: LateRowIdentity?,
    sender: String,
): StoredSenderPicture {
    val stored = row?.takeIf { it.storedPeer.equals(sender, ignoreCase = true) }
    return StoredSenderPicture(
        held = senderStored || stored != null,
        loader = stored?.storedLoader.takeUnless { senderStored },
    )
}

/**
 * #3635: reads MDK's presented chat row without network for a late refresh, returning its stored-avatar loader and
 * private-picture peer (never acquiring missing copies and dropping results while the lock screen shows).
 */
internal suspend fun WhiteNoiseAppState.storedConversationIdentity(update: NotificationUpdateFfi): LateRowIdentity? {
    val row = presentedNotificationChatRow(update) ?: return null
    val account = update.accountRef
    val item =
        chatListItemFromProjection(row.row, row.presentation, row.avatarAsset, activeAccountIdHex = update.accountIdHex)
    return lateRowIdentity(account, item)
}
