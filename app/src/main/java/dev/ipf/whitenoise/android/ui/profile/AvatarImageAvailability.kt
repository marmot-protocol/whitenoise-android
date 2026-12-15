package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.ui.common.GroupAvatarPresentation

/** Keep the editor's availability probe on the same source as the group image and its viewer. */
@Composable
internal fun GroupAvatarPresentation.rememberImageAvailable(): Boolean =
    image != null ||
        rememberAvatarImageAvailable(pictureUrl, pictureDomain, owner = profileOwner, publicUrl = legacyPublicUrl)

/**
 * Whether [pictureUrl] has a viewable image, loading it on a cache miss. That decode runs in [domain]'s worker:
 * the public profiles for a person's published picture, single-use for a group's URL picture.
 */
@Composable
internal fun rememberAvatarImageAvailable(
    pictureUrl: String?,
    domain: MediaTrustDomain,
    owner: String? = null,
    publicUrl: Boolean = false,
): Boolean {
    val available by produceState(
        initialValue = pictureUrl?.let { AvatarImageLoader.peek(it) != null } == true,
        key1 = pictureUrl,
        key2 = domain,
        key3 = owner to publicUrl,
    ) {
        value = pictureUrl?.let { url -> AvatarImageLoader.load(url, domain, owner, publicUrl) != null } == true
    }
    return available
}
