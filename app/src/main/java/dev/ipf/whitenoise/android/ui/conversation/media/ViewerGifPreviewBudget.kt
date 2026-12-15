package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.AnimationSourceAdmission
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import dev.ipf.whitenoise.android.media.MAX_ANIMATION_SOURCE_WORK_PIXELS
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.ViewerGifBudgetClassification
import dev.ipf.whitenoise.android.media.admitAnimationSource
import dev.ipf.whitenoise.android.media.classifyViewerGifBudget
import dev.ipf.whitenoise.android.media.decodeOwnedMedia
import dev.ipf.whitenoise.android.media.decodeViewerGifPlaybackDrawable
import dev.ipf.whitenoise.android.media.sandbox.ImageInspection
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodePolicy
import dev.ipf.whitenoise.android.media.sandbox.ViewerSvgRegion

/**
 * Decodes an in-bubble image attachment while routing received GIFs over the automatic preview
 * work budget straight to the preview-limit state without invoking either native decoder (#5365).
 */
internal suspend fun decodeBubbleAttachmentImage(
    bytes: ByteArray,
    mediaType: String,
    staticMaxEdgePx: Int,
    domain: MediaTrustDomain,
): DecodedAttachmentPresentation? {
    if (classifyViewerGifBudget(bytes) != ViewerGifBudgetClassification.None) {
        throw AttachmentTooLargeToPresentException(MAX_ANIMATION_SOURCE_WORK_PIXELS, bytes.size.toLong())
    }
    return decodeMessageAttachmentImage(
        bytes = bytes,
        mediaType = mediaType,
        staticMaxEdgePx = staticMaxEdgePx,
        domain = domain,
    )
}

/** Per-page explicit single-pass GIF playback state in the fullscreen viewer (#5365). */
internal class ViewerGifPlaybackState {
    var playableGif by mutableStateOf(false)
    var playAttempt by mutableIntStateOf(0)
        private set
    var playLoading by mutableStateOf(false)
    var activeSinglePass by mutableStateOf(false)
    private var consumedAttempt: Int = 0

    fun hasPendingPlay(): Boolean = playAttempt > consumedAttempt

    fun isActiveOrPending(): Boolean = activeSinglePass || hasPendingPlay()

    fun requestPlay() {
        if (playableGif && !hasPendingPlay() && !activeSinglePass) {
            playAttempt++
            playLoading = true
        }
    }

    fun consumePlayAttempt() {
        consumedAttempt = playAttempt
        playLoading = false
    }

    fun clearOnLeaveOrComplete(): Boolean {
        val hadActive = activeSinglePass
        consumedAttempt = playAttempt
        playLoading = false
        activeSinglePass = false
        return hadActive
    }
}

/** Result of loading and classifying one fullscreen viewer page. */
internal sealed interface ViewerPageLoadOutcome {
    data class ReuseOriginal(
        val inspection: ImageInspection?,
        val original: ViewerOriginalImage?,
    ) : ViewerPageLoadOutcome

    data class Ready(
        val presentation: DecodedAttachmentPresentation,
        val inspection: ImageInspection?,
        val original: ViewerOriginalImage?,
        val singlePassGif: Boolean = false,
    ) : ViewerPageLoadOutcome

    data class TooLarge(
        val playableGif: Boolean,
    ) : ViewerPageLoadOutcome

    data object Failed : ViewerPageLoadOutcome
}

/**
 * Loads one fullscreen viewer page, keeping both decoders idle for GIFs over the automatic
 * preview budget until the user explicitly taps Play (#5365).
 */
@Suppress("LongParameterList", "ReturnCount") // One explicit viewer decode boundary with fail-closed early exits.
internal suspend fun loadViewerPageOutcome(
    data: ByteArray,
    reference: MediaAttachmentReferenceFfi,
    domain: MediaTrustDomain,
    hasExistingPresentation: Boolean,
    promoteAnimation: Boolean,
    replaceTerminatedAnimation: Boolean,
    animateCurrent: Boolean,
    explicitGifPlayRequested: Boolean,
): ViewerPageLoadOutcome {
    if (data.size > MediaDecodePolicy.MAX_INPUT_BYTES) {
        return ViewerPageLoadOutcome.TooLarge(playableGif = false)
    }
    val automaticAdmission = admitAnimationSource(data)
    when (classifyViewerGifBudget(data, automaticAdmission)) {
        is ViewerGifBudgetClassification.PlayableInViewer -> {
            if (!explicitGifPlayRequested || !animateCurrent) {
                return ViewerPageLoadOutcome.TooLarge(playableGif = true)
            }
            val decoded =
                decodeOwnedMedia(
                    decode = {
                        decodeViewerGifPlaybackDrawable(data)?.let { DecodedAttachmentPresentation.Animated(it) }
                    },
                    discard = { it.releaseOwnedPresentation() },
                )
            return if (decoded != null) {
                ViewerPageLoadOutcome.Ready(decoded, inspection = null, original = null, singlePassGif = true)
            } else {
                ViewerPageLoadOutcome.Failed
            }
        }
        ViewerGifBudgetClassification.ExceedsViewerBudget ->
            return ViewerPageLoadOutcome.TooLarge(playableGif = false)
        ViewerGifBudgetClassification.None -> Unit
    }
    if (automaticAdmission is AnimationSourceAdmission.Refused) {
        return ViewerPageLoadOutcome.Failed
    }
    return loadStandardViewerPageOutcome(
        data = data,
        reference = reference,
        domain = domain,
        hasExistingPresentation = hasExistingPresentation,
        promoteAnimation = promoteAnimation,
        replaceTerminatedAnimation = replaceTerminatedAnimation,
        animateCurrent = animateCurrent,
    )
}

@Suppress("LongParameterList", "ReturnCount")
private suspend fun loadStandardViewerPageOutcome(
    data: ByteArray,
    reference: MediaAttachmentReferenceFfi,
    domain: MediaTrustDomain,
    hasExistingPresentation: Boolean,
    promoteAnimation: Boolean,
    replaceTerminatedAnimation: Boolean,
    animateCurrent: Boolean,
): ViewerPageLoadOutcome {
    val inspectedSource = inspectViewerSource(data)
    val inspected = inspectedSource?.image
    val isVector = inspected?.mime == "image/svg+xml"
    val staticSource = inspectedSource?.staticSource == true
    val source = inspected?.takeIf { staticSource }?.let { ViewerOriginalImage(data, it, domain) }
    if (hasExistingPresentation && !promoteAnimation && !replaceTerminatedAnimation) {
        return ViewerPageLoadOutcome.ReuseOriginal(inspected, source)
    }
    val decoded =
        if (isVector && source != null) {
            decodeViewerVectorPresentation(data, source)
        } else {
            decodeMessageAttachmentImage(
                bytes = data,
                animationAllowed = animateCurrent,
                mediaType = reference.mediaType,
                staticMaxEdgePx = MediaPipeline.VIEWER_MAX_EDGE_PX,
                viewerOriginalAnimation = true,
                domain = domain,
            )
        }
    return if (decoded != null) {
        if (decoded is DecodedAttachmentPresentation.Static) {
            // Queue the asynchronous texture upload before the next draw needs these pixels.
            decoded.bitmap.prepareToDraw()
        }
        ViewerPageLoadOutcome.Ready(decoded, inspected, source)
    } else {
        ViewerPageLoadOutcome.Failed
    }
}

private suspend fun decodeViewerVectorPresentation(
    data: ByteArray,
    source: ViewerOriginalImage,
): DecodedAttachmentPresentation? =
    decodeOwnedMedia(
        decode = {
            IsolatedMediaDecoder
                .svgRegion(
                    data,
                    ViewerSvgRegion(
                        0.0,
                        0.0,
                        source.inspection.width.toDouble(),
                        source.inspection.height.toDouble(),
                    ),
                    VIEWER_DETAIL_EDGE,
                )?.let { DecodedAttachmentPresentation.Static(it) }
        },
        discard = { it.releaseOwnedPresentation() },
    )
