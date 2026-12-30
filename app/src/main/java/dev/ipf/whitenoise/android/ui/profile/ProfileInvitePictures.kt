package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.ui.common.LocalInvitePictureHold
import dev.ipf.whitenoise.android.ui.common.allowedAvatarSource

/** Whether the profile being drawn belongs to an unanswered invitation. */
@Composable
private fun picturesHeld(): Boolean = LocalInvitePictureHold.current != null

/**
 * The picture this profile may use: [url], or only a private photo kept on this device while the person's
 * invitation is unanswered (#6279). The sheet's avatar, its availability probe and its viewer all read this one source.
 */
@Composable
internal fun heldProfilePicture(url: String?): String? = allowedAvatarSource(url, allowRemoteFetch = !picturesHeld())

/** The banner this profile may use: none while the person's invitation is unanswered. */
@Composable
internal fun heldProfileBanner(url: String?): String? = url.takeUnless { picturesHeld() }

/**
 * Whether the address check may contact the person's domain on open, which can be the host of their picture: for the
 * account itself and for someone it follows, but for the latter only once their invitation is accepted. A tap still
 * checks it at any time.
 */
@Composable
internal fun profileNip05Contact(
    self: Boolean,
    followed: Boolean?,
): Boolean? =
    when {
        self -> true
        followed == true && picturesHeld() -> false
        else -> followed
    }
