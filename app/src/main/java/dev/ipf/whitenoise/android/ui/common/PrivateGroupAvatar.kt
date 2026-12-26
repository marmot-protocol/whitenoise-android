package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.PicturePermission
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.core.forOwner
import dev.ipf.whitenoise.android.core.loadWhenAllowed
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/**
 * The photo the user keeps on this device for the person of a direct chat, and whether its file turned out to be
 * missing. The published picture behind a missing one is requested only while [pictures] allows it (#6279).
 */
@Composable
internal fun rememberPrivateGroupAvatar(
    appState: WhiteNoiseAppState,
    source: String?,
    accountRef: String?,
    profileOwner: String?,
    pictures: PicturePermission,
): Pair<ImageBitmap?, Boolean> {
    val lifetime = AvatarImageLoader.currentCacheLifetime()
    return key(appState, accountRef, source, lifetime, profileOwner, pictures) {
        val storedMissing = remember { mutableStateOf(false) }
        val image by rememberRecoverableAvatar(
            initialImage = source?.let { PrivateContactAvatarLoader.peek(it, accountRef) },
            enabled = source != null,
            awaitCached = {
                PrivateContactAvatarLoader.awaitCached(checkNotNull(source), accountRef, lifetime)
            },
        ) {
            loadWhenAllowed(pictures.forOwner(profileOwner)) {
                val stored = checkNotNull(source)
                PrivateContactAvatarLoader.load(stored, accountRef, profileOwner, allowRemoteFetch = it) {
                    storedMissing.value = true
                }
            }
        }
        image to storedMissing.value
    }
}
