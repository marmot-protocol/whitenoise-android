package dev.ipf.whitenoise.android.media.sandbox

import android.os.Bundle
import dev.ipf.whitenoise.android.media.AnimationTermination
import dev.ipf.whitenoise.android.media.admitAnimationSource
import dev.ipf.whitenoise.android.media.admitViewerGifAnimationSource

/** OPEN can widen only an explicit original-canvas request inside the existing admission limits. */
internal fun readViewerAnimationOutput(data: Bundle): ViewerAnimationOutput? =
    if (data.getBoolean("viewerOriginal")) {
        val singlePassGifBudget = data.getBoolean("viewerSinglePassGif")
        requireNotNull(
            ViewerAnimationOutput.fromDimensions(
                data.getInt("viewerWidth"),
                data.getInt("viewerHeight"),
                singlePassGifBudget = singlePassGifBudget,
            ),
        )
    } else {
        require(
            !data.containsKey("viewerWidth") &&
                !data.containsKey("viewerHeight") &&
                !data.containsKey("viewerSinglePassGif"),
        )
        null
    }

/** Writes viewer original-canvas and explicit single-pass GIF flags into an OPEN message bundle. */
internal fun writeViewerAnimationOutput(
    data: Bundle,
    viewerOutput: ViewerAnimationOutput?,
) {
    viewerOutput ?: return
    data.putBoolean("viewerOriginal", true)
    data.putInt("viewerWidth", viewerOutput.width)
    data.putInt("viewerHeight", viewerOutput.height)
    if (viewerOutput.singlePassGifBudget) data.putBoolean("viewerSinglePassGif", true)
}

/** Admits viewer output using either the automatic budget or the explicit single-pass GIF budget. */
internal fun admitViewerAnimationOutput(
    bytes: ByteArray,
    singlePassGifBudget: Boolean,
): ViewerAnimationOutput? {
    val admission = if (singlePassGifBudget) admitViewerGifAnimationSource(bytes) else admitAnimationSource(bytes)
    return ViewerAnimationOutput.fromAdmission(admission, singlePassGifBudget = singlePassGifBudget)
}

/** Maps a worker status code to a host termination reason; completion is valid only for single-pass GIF playback. */
internal fun animationStatusTermination(
    reason: Int,
    singlePassGifBudget: Boolean,
): AnimationTermination? =
    when (reason) {
        AnimationFrameProtocol.CODEC_REJECTED -> AnimationTermination.CodecRejected
        AnimationFrameProtocol.PLAYBACK_COMPLETED ->
            AnimationTermination.PlaybackCompleted.takeIf { singlePassGifBudget }
        else -> null
    }
