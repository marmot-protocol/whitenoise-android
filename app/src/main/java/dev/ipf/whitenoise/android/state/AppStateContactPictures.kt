package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader

/** The viewer's private display handle for [accountIdHex], or null when only the public identity applies. */
internal fun WhiteNoiseAppState.privateContactAvatarSource(
    accountIdHex: String,
    accountRef: String? = activeAccountRef,
): String? = contactAvatarSource(accountIdHex, accountRef)?.takeIf(PrivateContactAvatarLoader::isPrivate)

/** Read a roster photo without competing with the batch, preserving the viewer's private override. */
internal fun WhiteNoiseAppState.cachedContactAvatarSource(
    accountIdHex: String,
    accountRef: String?,
): String? {
    profileAccountRevisionForCompose(accountIdHex)
    val publicUrl = profiles.cachedAvatarUrl(accountIdHex)
    val picture = contactDetails.privatePicture(accountIdHex, accountRef) ?: return publicUrl
    return PrivateContactAvatarLoader.source(picture, publicUrl)
}
