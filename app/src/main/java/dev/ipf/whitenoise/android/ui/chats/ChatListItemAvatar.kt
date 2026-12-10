package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isPeerSourced
import dev.ipf.whitenoise.android.state.privateContactAvatarSource
import dev.ipf.whitenoise.android.ui.common.GroupAvatar

/**
 * The picture a chat row draws for [item], shared by every surface that lists chats. [followedAccount] is the direct
 * chat's peer, as public-key hex, for the followed-person badge; a caller whose avatar is clipped draws it outside.
 */
@Suppress("FunctionNaming")
@Composable
internal fun ChatListItemAvatar(
    item: ChatListItem,
    appState: WhiteNoiseAppState,
    accountRef: String?,
    title: String,
    size: Dp,
    followedAccount: String? = null,
) {
    val avatarAccount = chatListItemAvatarAccount(item)
    val pendingInvite = item.group.pendingConfirmation
    val fallbackPictureUrl =
        avatarAccount?.let {
            val privateSource = appState.privateContactAvatarSource(it, accountRef)
            if (pendingInvite) {
                privateSource
            } else {
                privateSource
                    ?: item.selectedAvatarUrl
                    ?: appState.avatarUrl(it)
            }
        }
    GroupAvatar(
        appState = appState,
        group = item.group,
        title = title,
        seed = item.selectedAvatarSeed ?: avatarAccount ?: item.group.groupIdHex,
        size = size,
        // A group without its own image shows its monogram, never a
        // member's photo; only direct chats borrow the peer's picture.
        // Only the account the projector names (the peer of an unnamed pair, an inviter)
        // lends its picture; MDK's selected avatar for a named group is ignored, as the
        // conversation header does. Pending invites never trigger remote HTTP(S) fetches.
        accountRef = accountRef,
        fallbackPictureUrl = fallbackPictureUrl,
        firstFrameAvatar = item.firstFrameAvatar.takeUnless { pendingInvite },
        durableAvatar = item.selectedAvatarAsset.takeUnless { pendingInvite },
        durableAvatarIsPersonPicture =
            !pendingInvite && item.selectedPresentation?.avatarSource?.isPeerSourced() == true,
        retainCompatibility = true,
        followedAccount = followedAccount,
    )
}

/**
 * The direct chat peer whose followed-person badge [item]'s avatar may carry: only for a direct chat listed for the
 * active account, whose follows are the ones known.
 */
internal fun chatListItemFollowedPeer(
    item: ChatListItem,
    accountRef: String?,
    activeAccountRef: String?,
): String? = chatListItemAvatarAccount(item)?.takeIf { item.isDm() && accountRef == activeAccountRef }
