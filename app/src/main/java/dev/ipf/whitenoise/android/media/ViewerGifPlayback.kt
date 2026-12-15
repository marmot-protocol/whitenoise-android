package dev.ipf.whitenoise.android.media

import android.graphics.drawable.Drawable
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder

/**
 * Explicit fullscreen single-pass playback for a received GIF attachment that exceeds the automatic
 * preview work budget while passing [admitViewerGifAnimationSource] (#5365).
 */
internal fun decodeViewerGifPlaybackDrawable(
    bytes: ByteArray,
    precomputedAdmission: AnimationSourceAdmission? = null,
): Drawable? {
    val admission = precomputedAdmission ?: admitViewerGifAnimationSource(bytes)
    return decodeAdmittedViewerGifAnimation(
        bytes = bytes,
        admission = admission,
    ) {
        IsolatedMediaDecoder.viewerGifPlaybackAnimation(bytes, admission)
    }
}

/**
 * Decodes an isolated animated drawable reusing a pre-walked [admission] from [admitAttachmentAnimation]
 * so the host does not walk the container a second time before handing bytes to the isolated worker (#5365).
 */
internal fun decodePreAdmittedAnimatedDrawable(
    bytes: ByteArray,
    admission: AnimationSourceAdmission,
    maxEdgePx: Int,
    viewerOriginal: Boolean,
): Drawable? {
    if (bytes.isEmpty()) return null
    return decodeAdmittedNativeAnimation(bytes, admission) {
        if (viewerOriginal) {
            IsolatedMediaDecoder.viewerAnimation(bytes, admission)
        } else {
            IsolatedMediaDecoder.animation(bytes, maxEdgePx)
        }
    }
}
