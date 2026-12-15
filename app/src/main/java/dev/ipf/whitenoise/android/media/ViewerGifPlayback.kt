package dev.ipf.whitenoise.android.media

import android.graphics.drawable.Drawable
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder

/**
 * Explicit fullscreen single-pass playback for a received GIF attachment that exceeds the automatic
 * preview work budget while passing [admitViewerGifAnimationSource] (#5365).
 */
internal fun decodeViewerGifPlaybackDrawable(bytes: ByteArray): Drawable? =
    decodeAdmittedViewerGifAnimation(bytes) {
        IsolatedMediaDecoder.viewerGifPlaybackAnimation(bytes)
    }
