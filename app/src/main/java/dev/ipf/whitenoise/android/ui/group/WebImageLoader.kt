package dev.ipf.whitenoise.android.ui.group

import androidx.compose.ui.graphics.ImageBitmap
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.media.MediaTrustDomain

/**
 * Loads a web search result or a typed address. It is no account's published profile, so it decodes single-use, and the
 * user asked for it here, so no chat decides about it.
 */
internal suspend fun loadWebImage(url: String): ImageBitmap? =
    AvatarImageLoader.load(
        url = url,
        domain = MediaTrustDomain.Unique,
        publicUrl = true,
        allowRemoteFetch = null,
    )
