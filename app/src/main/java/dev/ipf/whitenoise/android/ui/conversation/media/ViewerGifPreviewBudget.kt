package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.AnimationSourceAdmission
import dev.ipf.whitenoise.android.media.AttachmentAnimationAdmission
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import dev.ipf.whitenoise.android.media.DisplayBitmaps
import dev.ipf.whitenoise.android.media.MAX_ANIMATION_SOURCE_WORK_PIXELS
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.ViewerGifBudgetClassification
import dev.ipf.whitenoise.android.media.admitAttachmentAnimation
import dev.ipf.whitenoise.android.media.decodeOwnedMedia
import dev.ipf.whitenoise.android.media.decodeViewerGifPlaybackDrawable
import dev.ipf.whitenoise.android.media.sandbox.ImageInspection
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodePolicy
import dev.ipf.whitenoise.android.media.sandbox.ViewerSvgRegion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Decodes an in-bubble image attachment while running combined animation admission off the main thread,
 * routing received GIFs over the automatic preview budget straight to the preview-limit state, and
 * sharing the admission result with [decodeMessageAttachmentImage] (#5365).
 */
internal suspend fun decodeBubbleAttachmentImage(
    bytes: ByteArray,
    mediaType: String,
    staticMaxEdgePx: Int,
    domain: MediaTrustDomain,
    admit: (ByteArray) -> AttachmentAnimationAdmission = ::admitAttachmentAnimation,
): DecodedAttachmentPresentation? {
    val admitted = withContext(Dispatchers.Default) { admit(bytes) }
    if (admitted.viewerGifBudget != ViewerGifBudgetClassification.None) {
        throw AttachmentTooLargeToPresentException(MAX_ANIMATION_SOURCE_WORK_PIXELS, bytes.size.toLong())
    }
    return decodeMessageAttachmentImage(
        bytes = bytes,
        mediaType = mediaType,
        staticMaxEdgePx = staticMaxEdgePx,
        domain = domain,
        precomputedAdmission = admitted.automatic,
    )
}

/** Per-page explicit single-pass GIF playback state in the fullscreen viewer (#5365). */
internal class ViewerGifPlaybackState {
    var playableGif by mutableStateOf(false)
    var playAttempt by mutableIntStateOf(0)
        private set
    var playLoading by mutableStateOf(false)
    var playFailed by mutableStateOf(false)
    var activeSinglePass by mutableStateOf(false)
    private var consumedAttempt: Int = 0

    fun hasPendingPlay(): Boolean = playAttempt > consumedAttempt

    fun isActiveOrPending(): Boolean = activeSinglePass || hasPendingPlay()

    fun requestPlay() {
        if (playableGif && !hasPendingPlay() && !activeSinglePass) {
            playFailed = false
            playAttempt++
            playLoading = true
        }
    }

    fun markPlayFailed() {
        playableGif = true
        playFailed = true
        playLoading = false
        activeSinglePass = false
    }

    fun consumePlayAttempt() {
        consumedAttempt = playAttempt
        playLoading = false
    }

    fun clearOnLeaveOrComplete(): Boolean {
        val hadActive = activeSinglePass
        consumedAttempt = playAttempt
        playLoading = false
        playFailed = false
        activeSinglePass = false
        return hadActive
    }
}

/** Result of loading and classifying one fullscreen viewer page. */
internal sealed interface ViewerPageLoadOutcome {
    data class ReuseOriginal(
        val inspection: ImageInspection?,
        val original: ViewerOriginalImage?,
        val deferredRasterSource: ViewerDeferredRasterSource? = null,
    ) : ViewerPageLoadOutcome

    data class Ready(
        val presentation: DecodedAttachmentPresentation,
        val inspection: ImageInspection?,
        val original: ViewerOriginalImage?,
        val singlePassGif: Boolean = false,
        val deferredRasterSource: ViewerDeferredRasterSource? = null,
    ) : ViewerPageLoadOutcome

    data class TooLarge(
        val playableGif: Boolean,
    ) : ViewerPageLoadOutcome

    /** Explicit single-pass GIF playback failed to start; verified bytes stay ready for Play retry. */
    data object GifPlaybackFailed : ViewerPageLoadOutcome

    data object Failed : ViewerPageLoadOutcome
}

/**
 * Loads one fullscreen viewer page, running combined animation admission off the main thread, keeping
 * both decoders idle for GIFs over the automatic preview budget until the user taps Play, and reusing
 * the admission result on the subsequent host decode path (#5365).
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
    admit: (ByteArray) -> AttachmentAnimationAdmission = ::admitAttachmentAnimation,
): ViewerPageLoadOutcome {
    if (data.size > MediaDecodePolicy.MAX_INPUT_BYTES) {
        return ViewerPageLoadOutcome.TooLarge(playableGif = false)
    }
    val admitted = withContext(Dispatchers.Default) { admit(data) }
    when (val classification = admitted.viewerGifBudget) {
        is ViewerGifBudgetClassification.PlayableInViewer -> {
            if (!explicitGifPlayRequested || !animateCurrent) {
                return ViewerPageLoadOutcome.TooLarge(playableGif = true)
            }
            return decodeExplicitViewerGif(data, classification.admission)
        }
        ViewerGifBudgetClassification.ExceedsViewerBudget ->
            return ViewerPageLoadOutcome.TooLarge(playableGif = false)
        ViewerGifBudgetClassification.None -> Unit
    }
    if (admitted.automatic is AnimationSourceAdmission.Refused) {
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
        precomputedAdmission = admitted.automatic,
    )
}

private suspend fun decodeExplicitViewerGif(
    data: ByteArray,
    admission: AnimationSourceAdmission.Admitted,
): ViewerPageLoadOutcome {
    val decoded =
        try {
            decodeOwnedMedia(
                decode = {
                    decodeViewerGifPlaybackDrawable(data, precomputedAdmission = admission)
                        ?.let { DecodedAttachmentPresentation.Animated(it) }
                },
                discard = { it.releaseOwnedPresentation() },
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            null
        }
    return if (decoded != null) {
        ViewerPageLoadOutcome.Ready(decoded, inspection = null, original = null, singlePassGif = true)
    } else {
        ViewerPageLoadOutcome.GifPlaybackFailed
    }
}

/**
 * Loads a standard fullscreen viewer page. Non-SVG raster images skip eager [inspectViewerSource]
 * and receive their original source dimensions alongside the decoded bitmap from the single
 * isolated decode IPC, falling back to deferred inspection on zoom only when metadata is absent.
 */
@Suppress("LongParameterList", "ReturnCount")
private suspend fun loadStandardViewerPageOutcome(
    data: ByteArray,
    reference: MediaAttachmentReferenceFfi,
    domain: MediaTrustDomain,
    hasExistingPresentation: Boolean,
    promoteAnimation: Boolean,
    replaceTerminatedAnimation: Boolean,
    animateCurrent: Boolean,
    precomputedAdmission: AnimationSourceAdmission,
): ViewerPageLoadOutcome {
    val needsEagerInspect = !isVerifiedRasterMagicBytes(data)
    val inspectedSource =
        if (needsEagerInspect) {
            inspectViewerSource(data, precomputedAdmission = precomputedAdmission)
        } else {
            null
        }
    val eagerInspected = inspectedSource?.image
    val isVector = eagerInspected?.mime == "image/svg+xml"
    val staticSource =
        if (needsEagerInspect) {
            inspectedSource?.staticSource == true
        } else {
            precomputedAdmission is AnimationSourceAdmission.NotAnimation
        }
    val eagerSource = eagerInspected?.takeIf { staticSource }?.let { ViewerOriginalImage(data, it, domain) }
    val deferredRaster =
        if (!needsEagerInspect && staticSource && eagerInspected == null) {
            ViewerDeferredRasterSource(data, domain)
        } else {
            null
        }
    if (hasExistingPresentation && !promoteAnimation && !replaceTerminatedAnimation) {
        return ViewerPageLoadOutcome.ReuseOriginal(eagerInspected, eagerSource, deferredRaster)
    }
    val decoded =
        if (isVector && eagerSource != null) {
            decodeViewerVectorPresentation(data, eagerSource)
        } else {
            decodeMessageAttachmentImage(
                bytes = data,
                animationAllowed = animateCurrent,
                mediaType = reference.mediaType,
                staticMaxEdgePx = MediaPipeline.VIEWER_MAX_EDGE_PX,
                viewerOriginalAnimation = true,
                domain = domain,
                precomputedAdmission = precomputedAdmission,
            )
        }
    return if (decoded != null) {
        buildReadyViewerOutcome(
            decoded = decoded,
            data = data,
            domain = domain,
            staticSource = staticSource,
            needsEagerInspect = needsEagerInspect,
            eagerInspected = eagerInspected,
            eagerSource = eagerSource,
            deferredRaster = deferredRaster,
        )
    } else {
        ViewerPageLoadOutcome.Failed
    }
}

/** Assembles a [ViewerPageLoadOutcome.Ready], adopting original metadata from the decode IPC when present. */
@Suppress("LongParameterList")
private fun buildReadyViewerOutcome(
    decoded: DecodedAttachmentPresentation,
    data: ByteArray,
    domain: MediaTrustDomain,
    staticSource: Boolean,
    needsEagerInspect: Boolean,
    eagerInspected: ImageInspection?,
    eagerSource: ViewerOriginalImage?,
    deferredRaster: ViewerDeferredRasterSource?,
): ViewerPageLoadOutcome.Ready {
    if (decoded is DecodedAttachmentPresentation.Static) {
        // Queue the asynchronous texture upload before the next draw needs these pixels.
        decoded.bitmap.prepareToDraw()
    }
    val finalInspection =
        eagerInspected ?: (decoded as? DecodedAttachmentPresentation.Static)?.inspection
    val finalSource =
        eagerSource ?: finalInspection?.takeIf { staticSource }?.let { ViewerOriginalImage(data, it, domain) }
    val finalDeferred = if (finalSource == null && !needsEagerInspect && staticSource) deferredRaster else null
    return ViewerPageLoadOutcome.Ready(decoded, finalInspection, finalSource, deferredRasterSource = finalDeferred)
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
                )?.let(DisplayBitmaps::toHardwareForDisplay)
                ?.let { DecodedAttachmentPresentation.Static(it) }
        },
        discard = { it.releaseOwnedPresentation() },
    )
