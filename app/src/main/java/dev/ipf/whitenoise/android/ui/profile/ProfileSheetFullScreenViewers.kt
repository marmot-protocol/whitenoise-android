@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.ui.window.SecureFlagPolicy
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/**
 * The profile's banner and picture full-screen viewers. Each is composed only while the sheet passes its URL, which it
 * does while that viewer is open, so the sheet keeps the dismissal behavior it had inline (#4892 split).
 */
@Suppress("LongParameterList") // Both viewers' URLs and dismiss callbacks plus the sheet's title and seed.
@Composable
internal fun ProfileSheetFullScreenViewers(
    appState: WhiteNoiseAppState,
    title: String,
    seed: String,
    bannerUrl: String?,
    onDismissBanner: () -> Unit,
    pictureUrl: String?,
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
    if (pictureUrl != null) {
        AvatarFullScreenViewer(
            title = title,
            seed = seed,
            pictureUrl = pictureUrl,
            onDismiss = onDismissPicture,
            securePolicy = securePolicy,
            appState = appState,
        )
    }
}
