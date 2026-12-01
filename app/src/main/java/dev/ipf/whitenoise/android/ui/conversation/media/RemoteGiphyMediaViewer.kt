package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.media.AnimationTermination
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.ui.common.fullScreenSurfaceMotion
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.design.rememberPopupSurfaceMotion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val GIPHY_VIEWER_TAG = "giphy.viewer"

/**
 * Shows one GIPHY card in the shared zoomable media viewer. The card has already loaded these bytes, so the
 * viewer normally reads the shared cache; a refetch after eviction counts as the same explicit tap.
 */
@Composable
@Suppress("FunctionNaming", "LongMethod") // One viewer owns its decoded resource and animation recovery.
internal fun RemoteGiphyMediaViewer(
    media: RemoteGiphyMedia,
    request: RemoteGiphyMedia.ImageRequest,
    controller: ConversationController,
    onDismiss: () -> Unit,
) {
    val surface = rememberPopupSurfaceMotion(true, onDismiss, ownerKey = request)
    if (!surface.visible) return
    val sourceKey = remember(controller, request) { Any() }
    val animationsEnabled = rememberSystemAnimationsEnabled()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow
        .collectAsState()
    val animate = animationsEnabled && lifecycle.isAtLeast(Lifecycle.State.STARTED)
    val presentationState = remember(sourceKey) { mutableStateOf<DecodedAttachmentPresentation?>(null) }
    var presentation by presentationState
    OwnLatestAttachmentPresentation(sourceKey, presentationState)
    DisposableEffect(sourceKey, presentation) {
        val owned = presentation
        onDispose { owned?.releaseOwnedPresentation() }
    }
    var loading by remember(sourceKey) { mutableStateOf(true) }
    var failed by remember(sourceKey) { mutableStateOf(false) }
    var reloadToken by remember(sourceKey) { mutableIntStateOf(0) }
    var animationFailure by remember(sourceKey) { mutableStateOf<AnimationTermination?>(null) }
    val animationRecovery = remember(sourceKey) { ViewerAnimationRecovery() }
    ObserveViewerAnimationTermination(
        sourceKey = sourceKey,
        drawable = (presentation as? DecodedAttachmentPresentation.Animated)?.drawable,
        active = animate,
    ) { terminated, reason ->
        if ((presentation as? DecodedAttachmentPresentation.Animated)?.drawable === terminated) {
            animationFailure = reason
            if (animationRecovery.claim(reason)) reloadToken++
        }
    }

    LaunchedEffect(sourceKey, reloadToken, animate) {
        val current = presentation
        val promoteAnimation = animate && (current as? DecodedAttachmentPresentation.Static)?.animationDeferred == true
        if (current != null && !promoteAnimation && animationFailure == null) return@LaunchedEffect
        loading = true
        failed = false
        try {
            val decoded =
                giphyAcquisition.useBytes(
                    controller,
                    request,
                    mayDownload = { remoteGiphyNetworkAllowed(controller, manualRequest = true) },
                ) { bytes -> withViewerImageWork { decodeGiphyViewerPresentation(controller, request, bytes, animate) } }
            try {
                currentCoroutineContext().ensureActive()
                when {
                    !controller.ownsRetainedForegroundPresentation -> decoded?.releaseOwnedPresentation()
                    decoded == null -> failed = current == null
                    else -> {
                        animationFailure = null
                        presentation = decoded
                    }
                }
            } catch (cancelled: CancellationException) {
                decoded?.releaseOwnedPresentation()
                throw cancelled
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            failed = current == null
        }
        loading = false
    }

    val description = stringResource(R.string.giphy_media_preview)
    var scale by remember(sourceKey) { mutableFloatStateOf(1f) }
    var offset by remember(sourceKey) { mutableStateOf(Offset.Zero) }
    var chromeVisible by remember(sourceKey) { mutableStateOf(true) }
    Dialog(
        onDismissRequest = surface.dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(Modifier.fillMaxSize().then(fullScreenSurfaceMotion(surface)).testTag(GIPHY_VIEWER_TAG)) {
            MediaViewerFrame(
                senderLabel = media.attributionLabel(),
                recordedAtLabel = "",
                onDismiss = surface.dismiss,
                snackbarHostState = remember { SnackbarHostState() },
                actionOwner = sourceKey,
                chromeVisible = chromeVisible,
            ) {
                RemoteGiphyViewerBody(
                    presentation = presentation,
                    description = description,
                    animate = animate,
                    loading = loading,
                    failed = failed,
                    animationFailed = animationFailure != null && !loading,
                    scale = scale,
                    offset = offset,
                    onScaleChange = { scale = it },
                    onOffsetChange = { offset = it },
                    onChromeToggle = { chromeVisible = !chromeVisible },
                    onRetry = { reloadToken++ },
                )
            }
        }
    }
}

/** Zoomable pixels once decoded, otherwise the shared viewer's pending or failed state. */
@Composable
@Suppress("FunctionNaming", "LongParameterList") // Stateless viewer inputs mirror the shared viewport contract.
internal fun RemoteGiphyViewerBody(
    presentation: DecodedAttachmentPresentation?,
    description: String,
    animate: Boolean,
    loading: Boolean,
    failed: Boolean,
    animationFailed: Boolean,
    scale: Float,
    offset: Offset,
    onScaleChange: (Float) -> Unit,
    onOffsetChange: (Offset) -> Unit,
    onChromeToggle: () -> Unit,
    onRetry: () -> Unit,
) {
    if (presentation == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            when {
                failed -> MediaViewerLoadFailed(onRetry = onRetry)
                loading -> CircularProgressIndicator(color = MaterialTheme.colorScheme.onBackground)
            }
        }
        return
    }
    val (width, height) =
        when (presentation) {
            is DecodedAttachmentPresentation.Static -> presentation.bitmap.width to presentation.bitmap.height
            is DecodedAttachmentPresentation.Animated ->
                presentation.drawable.intrinsicWidth to presentation.drawable.intrinsicHeight
        }
    ImageViewerViewport(
        sourceKey = presentation,
        imageWidth = width,
        imageHeight = height,
        scale = scale,
        offset = offset,
        onScaleChange = onScaleChange,
        onOffsetChange = onOffsetChange,
        onChromeToggle = onChromeToggle,
    ) { imageModifier ->
        when (presentation) {
            is DecodedAttachmentPresentation.Static ->
                Image(
                    bitmap = presentation.toImageBitmap(),
                    contentDescription = description,
                    contentScale = ContentScale.FillBounds,
                    modifier = imageModifier,
                )
            is DecodedAttachmentPresentation.Animated ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    AnimatedDrawableAttachmentImage(
                        drawable = presentation.drawable,
                        active = animate && !animationFailed,
                        contentDescription = description,
                        contentScale = ContentScale.FillBounds,
                        modifier = imageModifier,
                    )
                    if (animationFailed) MediaViewerLoadFailed(onRetry = onRetry)
                }
        }
    }
}

/** Source-sized animation, or a full-size still when motion is off; GIPHY bytes always decode single-use. */
private suspend fun decodeGiphyViewerPresentation(
    controller: ConversationController,
    request: RemoteGiphyMedia.ImageRequest,
    bytes: ByteArray,
    animate: Boolean,
): DecodedAttachmentPresentation? =
    decodeOwnedByGiphyController(controller) {
        decodeMessageAttachmentImage(
            bytes = bytes,
            mediaType = request.mediaType,
            staticMaxEdgePx = MediaPipeline.VIEWER_MAX_EDGE_PX,
            animationAllowed = animate,
            viewerOriginalAnimation = true,
            domain = MediaTrustDomain.Unique,
        )
    }
