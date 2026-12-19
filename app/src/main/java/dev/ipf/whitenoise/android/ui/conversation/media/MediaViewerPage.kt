package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.offset
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.retryAttachmentTransfer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/** One viewer page; prepares its current decoded still for display before publishing the pixels. */
@Composable
internal fun ViewerPage(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    scale: Float,
    offset: Offset,
    onScaleChange: (Float) -> Unit,
    onOffsetChange: (Offset) -> Unit,
    mine: Boolean,
    isCurrent: Boolean,
    onChromeToggle: () -> Unit,
    imageBytes: (suspend () -> ByteArray)? = null,
    runtimeGeneration: Int = 0,
) {
    val latestImageBytes by rememberUpdatedState(imageBytes)
    // `sourceEpoch` is folded into the page key so a viewer that failed
    // its first decrypt at epoch 0 (typed reference not yet loaded) re-keys
    // and retries when the real reference arrives.
    val pageKey = listOf(controller, messageIdHex, attachmentIndex, reference.sourceEpoch, runtimeGeneration)
    val originalState = remember(pageKey) { ViewerOriginalSourceState() }
    var sourcePrepared by remember(pageKey) { mutableStateOf(false) }
    val animationsEnabled =
        dev.ipf.whitenoise.android.ui.common
            .rememberSystemAnimationsEnabled()
    val viewerLifecycle by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow
        .collectAsState()
    val detailCurrent = isCurrent && viewerLifecycle.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
    val animateCurrent = detailCurrent && animationsEnabled
    val cachedThumbnail =
        remember(pageKey) {
            controller
                .thumbnailFor(messageIdHex, attachmentIndex)
                ?.takeIf { MediaPipeline.canSeedStaticThumbnailFromMediaType(reference.mediaType) }
                ?.asImageBitmap()
        }
    val thumbhashImage = rememberThumbhashImage(reference.thumbhash)
    val presentationState = remember(pageKey) { mutableStateOf<DecodedAttachmentPresentation?>(null) }
    var presentation by presentationState
    OwnLatestAttachmentPresentation(pageKey, presentationState)
    var viewerFailed by remember(pageKey) { mutableStateOf(false) }
    // A verified image above the preview budget is not a failure: Retry cannot shrink it, Save and Share still work.
    var viewerTooLarge by remember(pageKey) { mutableStateOf(false) }
    val gifPlayback = remember(pageKey) { ViewerGifPlaybackState() }
    val animationRecovery = remember(pageKey) { ViewerAnimationRecovery() }
    var animationFailure by remember(pageKey) {
        mutableStateOf<dev.ipf.whitenoise.android.media.AnimationTermination?>(null)
    }
    var animationRestartRequested by remember(pageKey) { mutableStateOf(false) }
    var viewerReloadToken by remember(pageKey) { mutableIntStateOf(0) }
    val transfer =
        rememberTileTransfer(
            controller = controller,
            messageIdHex = messageIdHex,
            attachmentIndex = attachmentIndex,
            reference = reference,
            mine = mine,
            suppressed = false,
            observeNative = detailCurrent && presentation == null && latestImageBytes == null,
            failedLocally = viewerFailed,
        )
    ObserveViewerAnimationTermination(
        sourceKey = pageKey,
        drawable = (presentation as? DecodedAttachmentPresentation.Animated)?.drawable,
        active = animateCurrent,
    ) { terminated, reason ->
        if ((presentation as? DecodedAttachmentPresentation.Animated)?.drawable === terminated) {
            if (gifPlayback.activeSinglePass ||
                reason == dev.ipf.whitenoise.android.media.AnimationTermination.PlaybackCompleted
            ) {
                gifPlayback.clearOnLeaveOrComplete()
                presentation = null
                sourcePrepared = false
                viewerTooLarge = true
                gifPlayback.playableGif = true
                animationFailure = null
            } else {
                animationFailure = reason
                if (animationRecovery.claim(reason)) {
                    animationRestartRequested = true
                    sourcePrepared = false
                    viewerReloadToken++
                }
            }
        }
    }
    val (imageWidth, imageHeight) = viewerImageDimensions(originalState.inspection, presentation)
    LaunchedEffect(pageKey, viewerReloadToken, detailCurrent, animateCurrent, gifPlayback.playAttempt) {
        val promoteAnimation =
            animateCurrent && (presentation as? DecodedAttachmentPresentation.Static)?.animationDeferred == true
        if (!detailCurrent || (!animateCurrent && gifPlayback.isActiveOrPending())) {
            originalState.clearSource()
            sourcePrepared = false
            if (gifPlayback.clearOnLeaveOrComplete()) {
                presentation = null
                viewerTooLarge = true
            }
            return@LaunchedEffect
        }
        val replaceTerminatedAnimation = animationRestartRequested
        if (reusableViewerPresentation(presentation, promoteAnimation, replaceTerminatedAnimation, sourcePrepared)) {
            return@LaunchedEffect
        }
        viewerFailed = false
        viewerTooLarge = false
        gifPlayback.playLoading = gifPlayback.hasPendingPlay()
        try {
            val outcome =
                withContext(
                    dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
                        .element(controller.mediaTrustDomain),
                ) {
                    withViewerImageWork {
                        val data =
                            latestImageBytes?.invoke()
                                ?: attachmentBytes(controller, messageIdHex, attachmentIndex, reference, mine)
                        loadViewerPageOutcome(
                            data = data,
                            reference = reference,
                            domain = controller.mediaTrustDomain,
                            hasExistingPresentation = presentation != null,
                            promoteAnimation = promoteAnimation,
                            replaceTerminatedAnimation = replaceTerminatedAnimation,
                            animateCurrent = animateCurrent,
                            explicitGifPlayRequested = gifPlayback.hasPendingPlay(),
                        )
                    }
                }
            if (replaceTerminatedAnimation) animationRestartRequested = false
            when (outcome) {
                is ViewerPageLoadOutcome.ReuseOriginal -> {
                    originalState.applyReuse(outcome.inspection, outcome.original, outcome.deferredRasterSource)
                    sourcePrepared = true
                }
                is ViewerPageLoadOutcome.Ready -> {
                    animationFailure = null
                    originalState.apply(outcome.inspection, outcome.original, outcome.deferredRasterSource)
                    sourcePrepared = true
                    gifPlayback.playFailed = false
                    gifPlayback.activeSinglePass = outcome.singlePassGif
                    presentation = outcome.presentation
                }
                is ViewerPageLoadOutcome.TooLarge -> {
                    gifPlayback.playableGif = outcome.playableGif
                    gifPlayback.playFailed = false
                    viewerTooLarge = !promoteAnimation
                }
                ViewerPageLoadOutcome.GifPlaybackFailed -> {
                    gifPlayback.markPlayFailed()
                    viewerTooLarge = !promoteAnimation
                }
                ViewerPageLoadOutcome.Failed -> if (!promoteAnimation) viewerFailed = true
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: AttachmentTooLargeToPresentException) {
            animationRestartRequested = false
            gifPlayback.playableGif = false
            viewerTooLarge = !promoteAnimation
        } catch (_: Throwable) {
            animationRestartRequested = false
            viewerFailed = !promoteAnimation
        } finally {
            gifPlayback.consumePlayAttempt()
        }
    }
    deferredRasterInspectionEffect(pageKey, detailCurrent && scale > 1f, originalState, controller.mediaTrustDomain)
    DisposableEffect(pageKey, presentation) {
        val owned = presentation
        onDispose {
            owned?.releaseOwnedPresentation()
        }
    }

    ImageViewerViewport(
        sourceKey = pageKey,
        imageWidth = imageWidth,
        imageHeight = imageHeight,
        scale = scale,
        offset = offset,
        onScaleChange = onScaleChange,
        onOffsetChange = onOffsetChange,
        onChromeToggle = onChromeToggle,
        imageLayer = { geometry, preview ->
            ViewerImageDetailLayer(originalState.original, geometry, detailCurrent, preview = preview)
        },
    ) { imageModifier ->
        ViewerPagePresentationContent(
            presentation = presentation,
            reference = reference,
            imageModifier = imageModifier,
            animateCurrent = animateCurrent,
            animationFailure = animationFailure,
            animationRestartRequested = animationRestartRequested,
            cachedThumbnail = cachedThumbnail,
            thumbhashImage = thumbhashImage,
            viewerFailed = viewerFailed,
            viewerTooLarge = viewerTooLarge,
            onPlayAnimation = if (gifPlayback.playableGif && animationsEnabled) gifPlayback::requestPlay else null,
            animationPlayLoading = gifPlayback.playLoading,
            animationPlayFailed = gifPlayback.playFailed,
            transfer = transfer.takeIf { latestImageBytes == null },
            onRestartAnimation = {
                if (!animationRestartRequested) {
                    animationRestartRequested = true
                    sourcePrepared = false
                    viewerReloadToken++
                }
            },
            onRetryTransfer = {
                controller.retryAttachmentTransfer(
                    messageIdHex,
                    attachmentIndex,
                    onAccepted = { viewerReloadToken += 1 },
                    onFailure = { viewerFailed = true },
                )
            },
        )
    }
}

@Composable
@Suppress("FunctionNaming", "LongParameterList")
private fun androidx.compose.foundation.layout.BoxScope.ViewerPagePresentationContent(
    presentation: DecodedAttachmentPresentation?,
    reference: MediaAttachmentReferenceFfi,
    imageModifier: Modifier,
    animateCurrent: Boolean,
    animationFailure: dev.ipf.whitenoise.android.media.AnimationTermination?,
    animationRestartRequested: Boolean,
    cachedThumbnail: androidx.compose.ui.graphics.ImageBitmap?,
    thumbhashImage: androidx.compose.ui.graphics.ImageBitmap?,
    viewerFailed: Boolean,
    viewerTooLarge: Boolean,
    onPlayAnimation: (() -> Unit)?,
    animationPlayLoading: Boolean,
    animationPlayFailed: Boolean,
    transfer: TileTransfer?,
    onRestartAnimation: () -> Unit,
    onRetryTransfer: () -> Unit,
) {
    when (presentation) {
        is DecodedAttachmentPresentation.Static ->
            Image(
                bitmap = presentation.toImageBitmap(),
                contentDescription = MediaPipeline.safeDisplayName(reference.fileName),
                contentScale = ContentScale.FillBounds,
                modifier = imageModifier,
            )
        is DecodedAttachmentPresentation.Animated ->
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                AnimatedDrawableAttachmentImage(
                    drawable = presentation.drawable,
                    active = animateCurrent && animationFailure == null,
                    contentDescription = MediaPipeline.safeDisplayName(reference.fileName),
                    contentScale = ContentScale.FillBounds,
                    modifier = imageModifier,
                )
                if (animationFailure != null && !animationRestartRequested) {
                    MediaViewerLoadFailed(onRetry = onRestartAnimation)
                }
            }
        null ->
            MediaViewerPendingFrame(
                cachedThumbnail = cachedThumbnail,
                thumbhashImage = thumbhashImage,
                displayName = MediaPipeline.safeDisplayName(reference.fileName),
                failed = viewerFailed,
                tooLarge = viewerTooLarge,
                onPlayAnimation = onPlayAnimation,
                animationPlayLoading = animationPlayLoading,
                animationPlayFailed = animationPlayFailed,
                transfer = transfer,
                onRetry = onRetryTransfer,
            )
    }
}

/** Holds inspected and deferred-inspection source state for one visible viewer page. */
internal class ViewerOriginalSourceState {
    var original by mutableStateOf<ViewerOriginalImage?>(null)
    var deferredRaster by mutableStateOf<ViewerDeferredRasterSource?>(null)
    var inspection by mutableStateOf<dev.ipf.whitenoise.android.media.sandbox.ImageInspection?>(null)

    /** Releases retained original/deferred byte references when the page leaves the active viewport. */
    fun clearSource() {
        original = null
        deferredRaster = null
    }

    /** Adopts the inspection and original/deferred raster handles returned by [ViewerPageLoadOutcome.Ready]. */
    fun apply(
        inspected: dev.ipf.whitenoise.android.media.sandbox.ImageInspection?,
        resolvedOriginal: ViewerOriginalImage?,
        deferred: ViewerDeferredRasterSource?,
    ) {
        inspection = inspected
        original = resolvedOriginal
        deferredRaster = deferred
    }

    /**
     * Reattaches original/deferred source handles on [ViewerPageLoadOutcome.ReuseOriginal] without
     * clobbering already-resolved [inspection], rebuilding [original] directly when metadata is known.
     */
    fun applyReuse(
        inspected: dev.ipf.whitenoise.android.media.sandbox.ImageInspection?,
        resolvedOriginal: ViewerOriginalImage?,
        deferred: ViewerDeferredRasterSource?,
    ) {
        val resolvedInspection = inspected ?: inspection
        inspection = resolvedInspection
        if (resolvedOriginal != null) {
            original = resolvedOriginal
            deferredRaster = null
        } else if (resolvedInspection != null && deferred != null) {
            original = ViewerOriginalImage(deferred.bytes, resolvedInspection, deferred.domain)
            deferredRaster = null
        } else {
            original = null
            deferredRaster = deferred
        }
    }
}

/** Runs fallback deferred [inspectViewerSource] on zoom when decode metadata was absent; retryable on null. */
@Composable
private fun deferredRasterInspectionEffect(
    pageKey: Any,
    zoomedAndCurrent: Boolean,
    state: ViewerOriginalSourceState,
    domain: dev.ipf.whitenoise.android.media.MediaTrustDomain,
) {
    val deferred = state.deferredRaster
    val shouldInspect = zoomedAndCurrent && state.original == null && deferred != null
    LaunchedEffect(pageKey, shouldInspect, deferred) {
        if (!shouldInspect || deferred == null) return@LaunchedEffect
        val inspected =
            withContext(
                dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
                    .element(domain),
            ) {
                withViewerImageWork {
                    inspectViewerSource(
                        deferred.bytes,
                        precomputedAdmission = dev.ipf.whitenoise.android.media.AnimationSourceAdmission.NotAnimation,
                    )?.image
                }
            }
        // Keep deferredRaster intact when inspection transiently returns null so a later zoom retries.
        if (inspected != null) {
            state.apply(inspected, ViewerOriginalImage(deferred.bytes, inspected, deferred.domain), null)
        }
    }
}

internal fun viewerImageDimensions(
    originalInspection: dev.ipf.whitenoise.android.media.sandbox.ImageInspection?,
    presentation: DecodedAttachmentPresentation?,
): Pair<Int, Int> {
    val width =
        originalInspection?.width
            ?: when (presentation) {
                is DecodedAttachmentPresentation.Static -> presentation.bitmap.width
                is DecodedAttachmentPresentation.Animated -> presentation.drawable.intrinsicWidth
                null -> 0
            }
    val height =
        originalInspection?.height
            ?: when (presentation) {
                is DecodedAttachmentPresentation.Static -> presentation.bitmap.height
                is DecodedAttachmentPresentation.Animated -> presentation.drawable.intrinsicHeight
                null -> 0
            }
    return width to height
}
