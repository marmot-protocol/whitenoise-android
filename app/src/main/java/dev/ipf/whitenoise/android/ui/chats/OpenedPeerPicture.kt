package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.ui.graphics.ImageBitmap
import dev.ipf.marmotkit.AvatarAcquisitionStateFfi
import dev.ipf.marmotkit.AvatarAvailabilityFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.OpenedPeerAvatar
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isPeerSourced

/** Only a direct peer's missing, policy-held picture may borrow pixels from the opened profile. */
private fun ChatListItem.heldPeer(): String? {
    val held =
        selectedAvatarAsset?.availability == AvatarAvailabilityFfi.MISSING &&
            selectedAvatarAsset.acquisition == AvatarAcquisitionStateFfi.HELD_FOR_POLICY
    if (!held || !isDm()) return null
    return avatarAccount?.takeIf {
        selectedPresentation?.peerId == it && selectedPresentation.avatarSource.isPeerSourced()
    }
}

/** Read only the photo that the current viewer saw. A new URL, private override or cache clear wins immediately. */
internal fun WhiteNoiseAppState.openedPeerPicture(
    item: ChatListItem,
    viewer: String?,
    fallback: String?,
): ImageBitmap? {
    val peer = item.heldPeer() ?: return null
    val matches = viewer != null && viewer == activeAccountRef && fallback == item.selectedAvatarUrl
    return if (matches && fallback != null) {
        val expected = OpenedPeerAvatar(viewer, fallback, AvatarImageLoader.currentPublicProfileLifetime())
        if (profiles.openedPeerAvatars[peer] == expected) AvatarImageLoader.peek(fallback) else null
    } else {
        null
    }
}
