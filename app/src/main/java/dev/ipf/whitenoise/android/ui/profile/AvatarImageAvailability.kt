package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.core.forOwner
import dev.ipf.whitenoise.android.core.loadWhenAllowed
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.state.OpenedPeerAvatar
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.GroupAvatarPresentation
import dev.ipf.whitenoise.android.ui.common.LocalPicturePermission

/** Keep the editor's availability probe on the same source as the group image and its viewer. */
@Composable
internal fun GroupAvatarPresentation.rememberImageAvailable(): Boolean =
    image != null ||
        rememberAvatarImageAvailable(
            pictureUrl,
            pictureDomain,
            owner = profileOwner,
            publicUrl = legacyPublicUrl,
            permission = permission,
        )

/**
 * Whether [pictureUrl] has a viewable image, loading it on a cache miss. That decode runs in [domain]'s worker:
 * the public profiles for a person's published picture, single-use for a group's URL picture. A download that had to
 * wait asks [permission] again when its turn comes.
 */
@Composable
internal fun rememberAvatarImageAvailable(
    pictureUrl: String?,
    domain: MediaTrustDomain,
    owner: String? = null,
    publicUrl: Boolean = false,
    permission: PicturePermission? = LocalPicturePermission.current,
): Boolean {
    val available by produceState(
        initialValue = pictureUrl?.let { AvatarImageLoader.peek(it) != null } == true,
        key1 = pictureUrl,
        key2 = domain,
        key3 = Triple(owner, publicUrl, permission),
    ) {
        val loaded =
            pictureUrl?.let { url ->
                loadWhenAllowed(permission?.forOwner(owner)) {
                    AvatarImageLoader.load(url, domain, owner, publicUrl, allowRemoteFetch = it)
                }
            }
        value = loaded != null
    }
    return available
}

/**
 * Record the actual profile image only after it loads. A chat row can still have an older URL or be
 * waiting for its first acquisition result. Key the availability state so neither can inherit a prior success.
 */
@Composable
internal fun rememberOpenedProfileAvatar(
    appState: WhiteNoiseAppState,
    owner: PersonProfileOwner,
    peer: String?,
    url: String?,
): Boolean =
    key(owner, peer, url) {
        val viewer = appState.activeAccountRef
        val publicLifetime = remember { AvatarImageLoader.currentPublicProfileLifetime() }
        val lifetime = AvatarImageLoader.currentCacheLifetime()
        val blocks = appState.runtimeMirrors.blocks
        val withheld = blocks.isBlockedOrUnresolved(viewer, peer)
        LaunchedEffect(viewer, withheld, lifetime) {
            if (withheld || viewer == null || peer == null) return@LaunchedEffect
            if (url == null || PrivateContactAvatarLoader.isPrivate(url)) return@LaunchedEffect
            // The visible avatar can recover after the availability probe failed. Never issue a second request.
            AvatarImageLoader.awaitCached(url, lifetime) ?: return@LaunchedEffect
            if (owner.canAct() &&
                !blocks.isBlockedOrUnresolved(viewer, peer) &&
                publicLifetime == AvatarImageLoader.currentPublicProfileLifetime()
            ) {
                appState.profiles.openedPeerAvatars.put(peer, OpenedPeerAvatar(viewer, url, publicLifetime))
            }
        }
        rememberAvatarImageAvailable(url, AvatarImageLoader.publicProfiles(), peer)
    }
