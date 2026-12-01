package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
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

/**
 * Reads whether the active account follows [target] and hands the answer to [apply], unless a follow change landed
 * while the read was out: that change has set the row itself and its revision bump reads again (see
 * [confirmFollowingRead]).
 */
internal suspend fun WhiteNoiseAppState.confirmProfileFollowing(
    target: String,
    previous: Boolean?,
    apply: (Boolean?) -> Unit,
) = confirmFollowingRead(previous, { relationshipRevision }, { isFollowingProfile(target) }, apply)

/**
 * Applies [read]'s answer, or [previous] when it fails, only if [revision] did not move meanwhile. A seeded row can be
 * tapped while its confirmation is still reading; the older answer must not undo a follow change that succeeded.
 */
internal suspend fun confirmFollowingRead(
    previous: Boolean?,
    revision: () -> Long,
    read: suspend () -> Boolean?,
    apply: (Boolean?) -> Unit,
) {
    val started = revision()
    val confirmed = loadProfileFollowing(previous, read)
    if (revision() == started) apply(confirmed)
}
