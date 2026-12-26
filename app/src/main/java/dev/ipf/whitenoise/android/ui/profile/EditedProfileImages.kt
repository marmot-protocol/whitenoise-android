package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.ui.graphics.ImageBitmap
import dev.ipf.whitenoise.android.core.AvatarImageLoader

/**
 * Loads the banner of the profile being edited, decoded for a box [width] wide. It is the user's own, so no chat
 * decides about it.
 */
internal suspend fun loadEditedBanner(
    url: String,
    width: Int,
    owner: String?,
): ImageBitmap? {
    val domain = AvatarImageLoader.publicProfiles()
    return AvatarImageLoader.loadBanner(url, width, domain, owner, allowRemoteFetch = null)
}
