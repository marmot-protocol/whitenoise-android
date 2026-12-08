package dev.ipf.whitenoise.android.share

import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.notifications.NotificationPreviewToken
import dev.ipf.whitenoise.android.notifications.PictureIdentity
import dev.ipf.whitenoise.android.state.ChatListItem
import java.lang.ref.WeakReference

/**
 * Everything in memory that decides what a Direct Share publication contains, gathered without any system-service
 * call, bitmap render or lock, so an unchanged chat list can be recognised before the publisher does any of them.
 * [inFlightRevision] changes whenever a card holds, releases or replaces the shortcut a publication retains for it.
 * Pictures are held by weak identity only, as in a shortcut fingerprint.
 */
internal data class ShareInputSignature(
    val accountRef: String,
    val previewToken: NotificationPreviewToken,
    val targets: List<ShareTargetInput>,
    val inFlightRevision: Long = 0L,
)

/** One ranked target's inputs, including the contact and group-picture ownership that stamp its icon. */
internal data class ShareTargetInput(
    val groupIdHex: String,
    val title: String,
    val avatarUrl: String?,
    val localContactAvatar: Boolean,
    val picture: PictureIdentity,
    val peer: String?,
    val groupOwnsPicture: Boolean,
)

internal fun shareInputSignature(
    accountRef: String,
    previewToken: NotificationPreviewToken,
    candidates: List<ShareShortcutTarget>,
    chatsByGroup: Map<String, ChatListItem>,
    inFlightRevision: Long = 0L,
): ShareInputSignature =
    ShareInputSignature(
        accountRef = accountRef,
        previewToken = previewToken,
        inFlightRevision = inFlightRevision,
        targets =
            candidates.map { target ->
                val item = chatsByGroup[target.groupIdHex]
                val picture = target.avatarBitmap ?: AvatarImageLoader.peekBitmap(target.avatarUrl)
                ShareTargetInput(
                    groupIdHex = target.groupIdHex,
                    title = target.title,
                    avatarUrl = target.avatarUrl,
                    localContactAvatar = target.localContactAvatar,
                    picture = PictureIdentity(picture?.let { WeakReference<Any>(it) }),
                    peer = item?.avatarAccount,
                    groupOwnsPicture = item?.let(GroupProjector::ownsGroupPicture) ?: false,
                )
            },
    )
