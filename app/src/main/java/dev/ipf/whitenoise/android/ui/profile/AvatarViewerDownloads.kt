package dev.ipf.whitenoise.android.ui.profile

import dev.ipf.whitenoise.android.core.AvatarByteFetchResult
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.core.forOwner
import dev.ipf.whitenoise.android.core.loadWhenAllowed
import dev.ipf.whitenoise.android.media.MediaTrustDomain

private const val AVATAR_VIEWER_MAX_BYTES = 8 * 1024 * 1024

/**
 * The user's own photo behind the private handle [url], which decodes in its account's local domain inside the private
 * loader. A photo that is gone falls back to [owner]'s published picture, which [permission] may withhold.
 */
internal suspend fun loadPrivatePicture(
    url: String,
    owner: String?,
    permission: PicturePermission?,
): AvatarViewerImageState =
    loadWhenAllowed(permission?.forOwner(owner)) {
        AvatarImageLoader.load(url, MediaTrustDomain.Unique, owner, allowRemoteFetch = it)
    }?.let(AvatarViewerImageState::Local) ?: AvatarViewerImageState.Failed

/** The original bytes of [owner]'s published picture at [url], once [permission] lets its host be contacted. */
internal suspend fun loadOriginalBytes(
    url: String,
    owner: String?,
    publicUrl: Boolean,
    domain: MediaTrustDomain,
    permission: PicturePermission?,
): ByteArray? =
    loadWhenAllowed(permission?.forOwner(owner)) {
        val result =
            AvatarImageLoader.fetchBytes(
                url,
                AVATAR_VIEWER_MAX_BYTES,
                viewer = (domain as? MediaTrustDomain.PublicProfiles)?.account,
                owner = owner,
                publicUrl = publicUrl,
                allowRemoteFetch = it,
            )
        (result as? AvatarByteFetchResult.Success)?.bytes
    }
