package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople

/**
 * Whether the active account follows [accountIdHex] according to the follow list the app already holds, so the
 * profile's Follow row opens on its answer. Null when that list is unread or belongs to another account.
 */
@Composable
internal fun cachedProfileFollowing(
    appState: WhiteNoiseAppState,
    accountIdHex: String?,
): Boolean? = LocalFollowedPeople.current.followingOrNull(appState.activeAccountRef, accountIdHex)

/**
 * Whether the active account blocks [accountIdHex] according to the live block-list mirror, so the profile's Block
 * row opens on its answer. Null until the mirror holds the active account's list.
 */
internal fun mirroredProfileBlocked(
    appState: WhiteNoiseAppState,
    accountIdHex: String?,
): Boolean? = appState.runtimeMirrors.blocks.blockedOrNull(appState.activeAccountRef, accountIdHex)
