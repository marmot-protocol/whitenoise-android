package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatListAvatarFetchEligibility
import dev.ipf.whitenoise.android.state.isPeerSourced
import dev.ipf.whitenoise.android.state.openChatRowProfile
import dev.ipf.whitenoise.android.state.privateContactAvatarSource
import dev.ipf.whitenoise.android.ui.common.FollowedPersonBadge
import dev.ipf.whitenoise.android.ui.common.GroupAvatar
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.followedPersonBadgeSize

/**
 * A chat row's avatar with its pinned marker and, for a direct chat whose peer the active account follows
 * ([openableDmAvatarAccount]), the followed-person badge. The circular clip shapes only the profile ripple, so
 * neither marker is cut by it; when both are shown the pin moves to the top corner.
 */
@Composable
internal fun ChatRowAvatar(
    appState: WhiteNoiseAppState,
    item: ChatListItem,
    title: String,
    accountRef: String?,
    openableDmAvatarAccount: String?,
    profileTapEnabled: Boolean,
    interactionsEnabled: Boolean,
    pinned: Boolean,
    acceptsInput: () -> Boolean = { true },
    onOpenProfile: (String) -> Unit,
) {
    // Follows belong to the active account; a row listed for another account (the forward picker) gets no badge.
    val followedAccount = openableDmAvatarAccount?.takeIf { accountRef == appState.activeAccountRef }
    ChatRowAvatarMarkers(followedAccount, pinned) {
        Box(
            modifier =
                if (profileTapEnabled && openableDmAvatarAccount != null) {
                    // The row offers Open profile to screen readers and is the keyboard stop for this chat.
                    Modifier
                        .clip(CircleShape)
                        .clearAndSetSemantics {}
                        .focusProperties { canFocus = false }
                        .clickable(enabled = interactionsEnabled, role = Role.Button) {
                            if (acceptsInput()) {
                                appState.openChatRowProfile(item, accountRef, openableDmAvatarAccount, onOpenProfile)
                            }
                        }
                } else {
                    Modifier
                },
        ) {
            ChatListItemAvatar(item, appState, accountRef, title, CHAT_ROW_AVATAR_SIZE)
        }
    }
}

/**
 * Places the followed badge for [followedAccount] and the [pinned] marker around a chat row's [avatar], outside any
 * clip the avatar applies. The followed badge keeps the bottom corner it has on every person avatar; a pin shown with
 * it moves to the top corner.
 */
@Composable
internal fun ChatRowAvatarMarkers(
    followedAccount: String?,
    pinned: Boolean,
    avatar: @Composable () -> Unit,
) {
    val followed = LocalFollowedPeople.current.contains(followedAccount)
    Box {
        avatar()
        if (followed) {
            // Announced with the row, like the pin beside it.
            val description = stringResource(R.string.user_search_you_follow)
            FollowedPersonBadge(
                Modifier.align(Alignment.BottomEnd).semantics { contentDescription = description },
                followedPersonBadgeSize(CHAT_ROW_AVATAR_SIZE),
            )
        }
        if (pinned) {
            Surface(
                modifier = Modifier.align(if (followed) Alignment.TopEnd else Alignment.BottomEnd).size(20.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surface,
            ) {
                Box(contentAlignment = Alignment.Center) { PinnedBadge() }
            }
        }
    }
}

/** Offers [open] to the screen reader as the row's Open profile action while [acceptsInput] holds. */
internal fun Modifier.chatRowProfileAction(
    label: String,
    acceptsInput: () -> Boolean,
    open: () -> Unit,
): Modifier =
    semantics {
        if (acceptsInput()) {
            customActions =
                listOf(
                    CustomAccessibilityAction(label) {
                        open()
                        true
                    },
                )
        }
    }

internal val CHAT_ROW_AVATAR_SIZE = 52.dp

/**
 * The picture a chat row draws for [item], shared by every surface that lists chats. [followedAccount] is the direct
 * chat's peer, as public-key hex, for the followed-person badge; a caller whose avatar is clipped draws it outside.
 */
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
    val eligibility = appState.chatListAvatarFetchEligibility(item, accountRef)
    val picturesWithheld = eligibility.picturesWithheld
    val blockRemoteFetch = !eligibility.allowConversationRemoteFetch
    val fallbackPictureUrl =
        avatarAccount?.let {
            val privateSource = appState.privateContactAvatarSource(it, accountRef)
            if (blockRemoteFetch) {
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
        seed = item.avatarColorSeed,
        size = size,
        // A group without its own image shows its monogram, never a
        // member's photo; only direct chats borrow the peer's picture.
        // Only the account the projector names (the peer of an unnamed pair, an inviter)
        // lends its picture; MDK's selected avatar for a named group is ignored, as the
        // conversation header does. Pending/unresolved invites, left chats and blocked DMs never
        // fetch remotely.
        accountRef = accountRef,
        fallbackPictureUrl = fallbackPictureUrl,
        openedPeerPicture =
            if (blockRemoteFetch) null else appState.openedPeerPicture(item, accountRef, fallbackPictureUrl),
        firstFrameAvatar = item.firstFrameAvatar.takeUnless { picturesWithheld },
        durableAvatar = item.selectedAvatarAsset.takeUnless { picturesWithheld },
        durableAvatarIsPersonPicture =
            !picturesWithheld && item.selectedPresentation?.avatarSource?.isPeerSourced() == true,
        retainCompatibility = true,
        followedAccount = followedAccount,
        profileOwner = avatarAccount,
        allowRemoteFetch = !blockRemoteFetch,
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

/** Decoration follows the engine's typed attachment kind; text remains the production projected preview. */
@Composable
internal fun PinnedBadge(modifier: Modifier = Modifier) {
    Icon(
        painter = painterResource(R.drawable.ic_push_pin),
        contentDescription = stringResource(R.string.chat_pinned_badge),
        modifier = modifier.size(14.dp),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
