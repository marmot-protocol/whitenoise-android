package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.ToastMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople

/**
 * Whether the active account follows [accountIdHex] according to the follow list the app already holds, so the
 * profile's Follow row opens on its answer. Null when that list is unread, belongs to another account or was read
 * before the latest follow change.
 */
@Composable
internal fun cachedProfileFollowing(
    appState: WhiteNoiseAppState,
    accountIdHex: String?,
): Boolean? =
    LocalFollowedPeople.current.followingOrNull(
        accountRef = appState.activeAccountRef,
        relationshipRevision = appState.relationshipRevision,
        accountIdHex = accountIdHex,
    )

/**
 * Whether the active account blocks [accountIdHex] according to the live block-list mirror, so the profile's Block
 * row opens on its answer. Null until the mirror holds the active account's list.
 */
internal fun mirroredProfileBlocked(
    appState: WhiteNoiseAppState,
    accountIdHex: String?,
): Boolean? = appState.runtimeMirrors.blocks.blockedOrNull(appState.activeAccountRef, accountIdHex)

/** What the profile's Follow row shows: its action, whether it can be tapped and whether work is out. */
internal data class ProfileFollowRowState(
    val enabled: Boolean,
    val inProgress: Boolean,
    val showsUnfollow: Boolean,
)

/** Offers the opposite of [following]. A write in progress ([busy]) shows progress but can still be reversed. */
internal fun profileFollowRowState(
    following: Boolean?,
    loading: Boolean,
    busy: Boolean,
    creatingChat: Boolean,
): ProfileFollowRowState =
    ProfileFollowRowState(
        enabled = following != null && !loading && !creatingChat,
        // Unknown-after-failure is a settled state, not a pending one — spinning
        // on it would be indistinguishable from a read that never returns.
        inProgress = loading || busy,
        showsUnfollow = following == true,
    )

/**
 * The Follow row and the tap that reverses it. [contact] is whether the account follows the person, or null while the
 * follow list is still being read (#4803 looks up a contact's NIP-05 address without a tap).
 */
internal class ProfileFollowAction(
    val row: ProfileFollowRowState,
    val contact: Boolean?,
    val toggle: () -> Unit,
)

/**
 * The active account's Follow row for [hex], or a disabled one when it is null. The held follow list answers the
 * first frame and a read confirms it; a choice still being sent keeps showing across sheets. [onFeedback] receives
 * the notice when a choice fails while this sheet is open.
 */
@Composable
internal fun rememberProfileFollowAction(
    appState: WhiteNoiseAppState,
    owner: PersonProfileOwner,
    hex: String?,
    creatingChat: Boolean,
    onFeedback: (ToastMessage) -> Unit,
): ProfileFollowAction {
    val follows = appState.profileFollows
    val account = appState.activeAccountRef
    val seed = cachedProfileFollowing(appState, hex)
    val follow =
        remember(follows, account, hex) {
            if (account != null && hex != null) follows.follow(account, hex, seed) else null
        }
    var loading by remember(follow) { mutableStateOf(false) }
    // Whether a read has finished, so an unanswered follow list stays unknown rather than "not a contact" (#4803).
    var read by remember(follow) { mutableStateOf(false) }
    val busy = follow?.wanted != null
    LaunchedEffect(follow, appState.relationshipRevision, busy) {
        if (follow == null || busy) return@LaunchedEffect
        loading = follow.confirmed == null
        try {
            follows.confirm(follow)
            read = true
        } finally {
            loading = false
        }
    }
    val currentFeedback by rememberUpdatedState(onFeedback)
    LaunchedEffect(follow, follow?.failure) {
        val failure = follow?.failure ?: return@LaunchedEffect
        follow.failure = null
        if (owner.canAct()) currentFeedback(failure)
    }
    val row = profileFollowRowState(follow?.following, loading, busy, creatingChat)
    return ProfileFollowAction(row, follow?.following ?: false.takeIf { read }) {
        if (follow != null && row.enabled && owner.canAct()) follows.toggle(follow)
    }
}
