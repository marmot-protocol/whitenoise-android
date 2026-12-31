@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.nostr

import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutBoundsHolder
import androidx.compose.ui.layout.LayoutModifier
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.ui.MarkdownInlineMedia
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCopier
import dev.ipf.whitenoise.android.ui.conversation.media.ImageViewerViewport
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive

/** Keeps the image request across the article's event data screen, within one cache lifetime. */
@Composable
internal fun rememberNostrReaderImageRequest(eventId: String): MutableState<Boolean> {
    val lifetime = AvatarImageLoader.currentCacheLifetime()
    return remember(eventId, lifetime) { mutableStateOf(false) }
}

/** Shares one explicit image request among visible article panes. */
@Composable
internal fun rememberNostrReaderImages(
    requested: MutableState<Boolean>,
    inlineImages: Map<MarkdownInlineFfi, String>,
    viewport: LayoutBoundsHolder,
): MarkdownInlineMedia {
    val clipboard = rememberClipboardCopier()
    val copyLabel = stringResource(R.string.copy)
    return remember(inlineImages, viewport, requested, clipboard, copyLabel) {
        MarkdownInlineMedia(
            resolve = inlineImages::get,
            render = { url, alt ->
                NostrEventImagePane(
                    url = url,
                    readerRequested = requested.value,
                    readerViewport = viewport,
                    onRequestReaderImages = { requested.value = true },
                    altText = alt,
                    onCopy = { clipboard.copy(url, copyLabel) },
                )
            },
        )
    }
}

/** Uses the bounded public-image fetch path, only after an explicit tap. */
@Composable
internal fun NostrEventImagePane(
    url: String,
    loadImage: (suspend (String, Int) -> ImageBitmap?)? = null,
    compact: Boolean = false,
    initiallyRequested: Boolean = false,
    onFullscreenDismiss: (() -> Unit)? = null,
    readerRequested: Boolean = false,
    readerViewport: LayoutBoundsHolder? = null,
    onRequestReaderImages: (() -> Unit)? = null,
    altText: String? = null,
    onCopy: (() -> Unit)? = null,
) {
    val lifetime = AvatarImageLoader.currentCacheLifetime()
    // A link tap belongs to its original runtime; cache invalidation must not replay that consent.
    val initialRequestLifetime = remember(url, initiallyRequested) { lifetime }
    val requestInitially = initiallyRequested && initialRequestLifetime == lifetime
    var explicitAttempts by remember(url, lifetime, initiallyRequested) { mutableIntStateOf(0) }
    val visible = remember { mutableStateOf(false) }
    val presentation =
        rememberNostrImagePresentation(
            url,
            loadImage,
            requestInitially,
            explicitAttempts,
            readerRequested,
            visible,
        )
    var fullscreen by remember(url, lifetime, initiallyRequested) { mutableStateOf(requestInitially) }
    val viewDescription = stringResource(R.string.nostr_event_view_image)
    NostrImageLayout(
        presentation = presentation,
        viewLabel = viewDescription,
        altText = altText?.takeIf(String::isNotBlank),
        compact = compact,
        modifier = Modifier.trackNostrImageVisibility(readerViewport) { visible.value = it },
        onOpen = { fullscreen = true },
        onCopy = onCopy,
        onAction = {
            if (!readerRequested && onRequestReaderImages != null) {
                onRequestReaderImages()
            }
            explicitAttempts++
        },
    )

    if (fullscreen) {
        presentation.image?.let { bitmap ->
            NostrFullscreenImage(bitmap = bitmap, onDismiss = {
                fullscreen = false
                onFullscreenDismiss?.invoke()
            })
        }
    }
}

/** Loads a requested pane and stops automatic work when its position leaves the viewport. */
@Composable
private fun rememberNostrImagePresentation(
    url: String,
    loadImage: (suspend (String, Int) -> ImageBitmap?)?,
    requestInitially: Boolean,
    explicitAttempts: Int,
    readerRequested: Boolean,
    visible: State<Boolean>,
): NostrImagePresentation {
    val lifetime = AvatarImageLoader.currentCacheLifetime()
    val explicit = requestInitially || explicitAttempts > 0
    val automatic = readerRequested && visible.value && !explicit
    var image by remember(url, lifetime) { mutableStateOf(AvatarImageLoader.peekBanner(url, IMAGE_WIDTH_PX)) }
    var failed by remember(url, lifetime) { mutableStateOf(false) }
    LaunchedEffect(url, lifetime, requestInitially, explicitAttempts, automatic) {
        if ((!explicit && !automatic) || image != null) return@LaunchedEffect
        failed = false
        image =
            loadNostrEventImage(url, loadImage, explicit) {
                isActive && visible.value && AvatarImageLoader.currentCacheLifetime() == lifetime
            }
        failed = image == null
    }
    return NostrImagePresentation(image, failed, explicit || readerRequested || image != null)
}

/** Uses the scrolling reader's bounds even when a sibling keeps this image's lazy item composed. */
private fun Modifier.trackNostrImageVisibility(
    viewport: LayoutBoundsHolder?,
    onChanged: (Boolean) -> Unit,
): Modifier =
    if (viewport == null) {
        this
    } else {
        onVisibilityChanged(minFractionVisible = 0.01f, viewportBounds = viewport, callback = onChanged)
    }

/** An explicit tap retries the image while other visible panes respect the loader's backoff. */
private suspend fun loadNostrEventImage(
    url: String,
    loadImage: (suspend (String, Int) -> ImageBitmap?)?,
    explicit: Boolean,
    allowRemoteFetch: () -> Boolean,
): ImageBitmap? {
    val safeUrl = safeNostrMediaUrl(url) ?: return null
    return try {
        when {
            loadImage != null -> loadImage(safeUrl, IMAGE_WIDTH_PX)
            explicit -> AvatarImageLoader.retryBanner(safeUrl, IMAGE_WIDTH_PX, MediaTrustDomain.Unique)
            else ->
                AvatarImageLoader.loadBanner(
                    safeUrl,
                    IMAGE_WIDTH_PX,
                    MediaTrustDomain.Unique,
                    publicUrl = true,
                    allowRemoteFetch = allowRemoteFetch,
                )
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
}

private data class NostrImagePresentation(
    val image: ImageBitmap?,
    val failed: Boolean,
    val requested: Boolean,
)

/** Keeps one visible state in the pane and makes the loaded bitmap itself the viewer action. */
@Composable
private fun NostrImageLayout(
    presentation: NostrImagePresentation,
    viewLabel: String,
    altText: String?,
    compact: Boolean,
    modifier: Modifier,
    onOpen: () -> Unit,
    onAction: () -> Unit,
    onCopy: (() -> Unit)?,
) {
    val actionHeight = 48.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
    val copyLabel = stringResource(R.string.copy)
    val copyAction =
        if (onCopy == null || presentation.image != null) {
            Modifier
        } else {
            Modifier.semantics {
                customActions =
                    listOf(
                        CustomAccessibilityAction(copyLabel) {
                            onCopy()
                            true
                        },
                    )
            }
        }
    val bitmap = presentation.image
    val isLoading = bitmap == null && presentation.requested && !presentation.failed
    // Keep taps on image progress and failure text inside the pane.
    val imageStatusTouch =
        if (compact && bitmap == null && presentation.requested) {
            Modifier.pointerInput(Unit) { detectTapGestures(onTap = {}) }
        } else {
            Modifier
        }
    Box(
        modifier
            .fillMaxWidth()
            .then(NostrImageHeight(presentation, actionHeight, compact))
            .then(copyAction)
            .then(imageStatusTouch),
        contentAlignment = Alignment.Center,
    ) {
        when {
            bitmap != null ->
                Image(
                    bitmap = bitmap,
                    contentDescription = altText ?: viewLabel,
                    contentScale = ContentScale.Fit,
                    modifier =
                        Modifier.fillMaxSize().combinedClickable(
                            onClickLabel = viewLabel,
                            role = Role.Button,
                            onLongClickLabel = copyLabel.takeIf { onCopy != null },
                            onLongClick = onCopy,
                            onClick = onOpen,
                        ),
                )
            isLoading -> NostrImageProgress(altText)
            presentation.failed -> NostrImageFailure(compact, actionHeight, altText, onAction)
            else -> NostrImageAction(viewLabel, actionHeight, onAction, R.drawable.ic_image, status = altText)
        }
    }
}

/** Keeps the image description available while the progress indicator replaces its action. */
@Composable
private fun NostrImageProgress(altText: String?) {
    val modifier = if (altText == null) Modifier else Modifier.semantics { contentDescription = altText }
    CircularProgressIndicator(modifier = modifier, color = LocalContentColor.current)
}

private val CompactImageHeight = 96.dp

/** Shows the failure when there is room and reserves the full Retry touch target at large text sizes. */
@Composable
private fun NostrImageFailure(
    compact: Boolean,
    actionHeight: Dp,
    altText: String?,
    onRetry: () -> Unit,
) {
    val failure = stringResource(R.string.nostr_event_image_failed)
    val retry = stringResource(R.string.retry)
    val messageHeight = CompactImageHeight - actionHeight
    if (compact && messageHeight < 32.dp) {
        NostrImageAction(retry, actionHeight, onRetry, narrowIcon = R.drawable.ic_refresh, status = failure)
    } else {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            val description = altText?.takeUnless { compact }
            Text(
                if (description == null) failure else "$failure\n$description",
                modifier =
                    if (compact) Modifier.heightIn(max = messageHeight) else Modifier.weight(1f, fill = false),
                style = if (compact) MaterialTheme.typography.labelMedium else LocalTextStyle.current,
                maxLines = if (description == null) 2 else Int.MAX_VALUE,
                overflow = TextOverflow.Ellipsis,
            )
            NostrImageAction(retry, actionHeight, onRetry, narrowIcon = R.drawable.ic_refresh)
        }
    }
}

/** Uses the same image height in regular measurements and in quoted or tabular content. */
private data class NostrImageHeight(
    val presentation: NostrImagePresentation,
    val actionHeight: Dp,
    val compact: Boolean,
) : LayoutModifier {
    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints,
    ): MeasureResult {
        val heightPx = constraints.constrainHeight(preferredHeight(constraints.maxWidth))
        val content = measurable.measure(constraints.copy(minHeight = heightPx, maxHeight = heightPx))
        return layout(content.width, content.height) { content.placeRelative(0, 0) }
    }

    override fun IntrinsicMeasureScope.minIntrinsicHeight(
        measurable: IntrinsicMeasurable,
        width: Int,
    ): Int = preferredHeight(width)

    override fun IntrinsicMeasureScope.maxIntrinsicHeight(
        measurable: IntrinsicMeasurable,
        width: Int,
    ): Int = preferredHeight(width)

    /** Keeps one sizing rule across the actual pane and its quote or table allocation. */
    private fun Density.preferredHeight(widthPx: Int): Int {
        val bitmap = presentation.image
        val width = widthPx.toDp()
        return when {
            !presentation.requested -> actionHeight
            compact -> maxOf(actionHeight, CompactImageHeight)
            bitmap != null -> (width * (bitmap.height.toFloat() / bitmap.width)).coerceIn(48.dp, 240.dp)
            else -> {
                val minimum = actionHeight * 2
                (width / DEFAULT_ARTICLE_IMAGE_ASPECT).coerceIn(minimum, maxOf(minimum, 240.dp))
            }
        }.roundToPx()
    }
}

/** Shares the text action styling between initial display and retry. */
@Composable
private fun NostrImageAction(
    label: String,
    minHeight: Dp,
    onClick: () -> Unit,
    narrowIcon: Int,
    status: String? = null,
) {
    val statusModifier = if (status == null) Modifier else Modifier.semantics { stateDescription = status }
    TextButton(
        onClick = onClick,
        colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current),
        modifier = Modifier.fillMaxWidth().heightIn(min = minHeight).then(statusModifier),
        contentPadding = PaddingValues(vertical = 8.dp),
    ) {
        // Put horizontal padding on the label so even a very narrow cell has room for the icon.
        Layout(content = {
            Text(
                label,
                modifier = Modifier.padding(horizontal = 12.dp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(painterResource(narrowIcon), contentDescription = label)
        }) { (text, symbol), constraints ->
            val content = if (text.minIntrinsicWidth(constraints.maxHeight) <= constraints.maxWidth) text else symbol
            val placeable = content.measure(constraints)
            layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
        }
    }
}

/** Public images enter the same chrome and viewport as chat, without attachment-only actions. */
@Composable
private fun NostrFullscreenImage(
    bitmap: ImageBitmap,
    onDismiss: () -> Unit,
) {
    val surface =
        dev.ipf.whitenoise.android.ui.design
            .rememberPopupSurfaceMotion(true, onDismiss, ownerKey = bitmap)
    if (!surface.visible) return
    var scale by remember(bitmap) { mutableFloatStateOf(1f) }
    var offset by remember(bitmap) { mutableStateOf(Offset.Zero) }
    var chromeVisible by remember(bitmap) { mutableStateOf(true) }
    Dialog(
        onDismissRequest = surface.dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        androidx.compose.foundation.layout.Box(
            Modifier.fillMaxSize().then(
                dev.ipf.whitenoise.android.ui.common
                    .fullScreenSurfaceMotion(surface),
            ),
        ) {
            MediaViewerFrame(
                senderLabel = stringResource(R.string.nostr_event_type_image),
                recordedAtLabel = "",
                onDismiss = surface.dismiss,
                snackbarHostState = remember { SnackbarHostState() },
                actionOwner = bitmap,
                chromeVisible = chromeVisible,
            ) {
                ImageViewerViewport(
                    sourceKey = bitmap,
                    imageWidth = bitmap.width,
                    imageHeight = bitmap.height,
                    scale = scale,
                    offset = offset,
                    onScaleChange = { scale = it },
                    onOffsetChange = { offset = it },
                    onChromeToggle = { chromeVisible = !chromeVisible },
                ) { imageModifier ->
                    Image(
                        bitmap = bitmap,
                        contentDescription = stringResource(R.string.nostr_event_type_image),
                        contentScale = ContentScale.FillBounds,
                        modifier = imageModifier,
                    )
                }
            }
        }
    }
}

private const val IMAGE_WIDTH_PX = 1440
private const val DEFAULT_ARTICLE_IMAGE_ASPECT = 16f / 9f
