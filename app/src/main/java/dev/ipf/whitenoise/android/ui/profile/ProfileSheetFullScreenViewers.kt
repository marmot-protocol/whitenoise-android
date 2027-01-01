@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.ui.window.SecureFlagPolicy
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/**
 * The sheet supplies the same selected picture and original byte reader to the full-screen viewer.
 */
@Suppress("LongParameterList") // Both viewers' URLs and dismiss callbacks plus the sheet's title and seed.
@Composable
internal fun ProfileSheetFullScreenViewers(
    appState: WhiteNoiseAppState,
    title: String,
    seed: String,
    bannerUrl: String?,
    onDismissBanner: () -> Unit,
    picture: ProfileAvatar?,
    onDismissPicture: () -> Unit,
    securePolicy: SecureFlagPolicy,
) {
    if (bannerUrl != null) {
        AvatarFullScreenViewer(
            title = title,
            seed = seed,
            pictureUrl = bannerUrl,
            onDismiss = onDismissBanner,
            securePolicy = securePolicy,
            appState = appState,
        )
    }
    if (picture != null) {
        AvatarFullScreenViewer(
            title = title,
            seed = seed,
            pictureUrl = picture.url,
            picture = picture.image,
            readLocalBytes = picture.readBytes,
            onDismiss = onDismissPicture,
            securePolicy = securePolicy,
            appState = appState,
        )
    }
}
