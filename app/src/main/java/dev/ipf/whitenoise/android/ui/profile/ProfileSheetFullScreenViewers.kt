@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.ui.window.SecureFlagPolicy

/**
 * The profile's banner and picture full-screen viewers. Each is composed only while its own state
 * says it is open, so the sheet keeps the dismissal behavior it had inline (#4892 split).
 */
@Suppress("LongParameterList") // Both viewers' URLs, open flags and dismiss callbacks plus the sheet's title and seed.
@Composable
internal fun ProfileSheetFullScreenViewers(
    title: String,
    seed: String,
    bannerUrl: String?,
    bannerOpen: Boolean,
    onDismissBanner: () -> Unit,
    pictureUrl: String?,
    pictureOpen: Boolean,
    onDismissPicture: () -> Unit,
    securePolicy: SecureFlagPolicy,
) {
    if (bannerOpen && bannerUrl != null) {
        AvatarFullScreenViewer(
            title = title,
            seed = seed,
            pictureUrl = bannerUrl,
            onDismiss = onDismissBanner,
            securePolicy = securePolicy,
        )
    }
    if (pictureOpen && pictureUrl != null) {
        AvatarFullScreenViewer(
            title = title,
            seed = seed,
            pictureUrl = pictureUrl,
            onDismiss = onDismissPicture,
            securePolicy = securePolicy,
        )
    }
}
