@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.nostr

import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.ui.MarkdownInlineMedia
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCopier
import dev.ipf.whitenoise.android.ui.conversation.media.ImageViewerViewport
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive

/** Shares one explicit image request among visible panes for this reader and cache lifetime. */
@Composable
internal fun rememberNostrReaderImages(
    eventId: String,
    inlineUrls: Set<String>,
): MarkdownInlineMedia {
    val lifetime = AvatarImageLoader.currentCacheLifetime()
    val requested = remember(eventId, lifetime) { mutableStateOf(false) }
    val clipboard = rememberClipboardCopier()
    val copyLabel = stringResource(R.string.copy)
    return remember(inlineUrls, requested, clipboard, copyLabel) {
        MarkdownInlineMedia(
            resolve = { inline -> nostrInlineImageDestination(inline)?.takeIf { it in inlineUrls } },
            render = { url, alt ->
                NostrEventImagePane(
                    url = url,
                    readerRequested = requested.value,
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
    onRequestReaderImages: (() -> Unit)? = null,
    altText: String? = null,
    onCopy: (() -> Unit)? = null,
) {
    val lifetime = AvatarImageLoader.currentCacheLifetime()
    // A link tap belongs to its original runtime; cache invalidation must not replay that consent.
    val initialRequestLifetime = remember(url, initiallyRequested) { lifetime }
    val requestInitially = initiallyRequested && initialRequestLifetime == lifetime
    var explicitAttempts by remember(url, lifetime, initiallyRequested) { mutableIntStateOf(0) }
    val attempt = explicitAttempts + if (requestInitially || readerRequested) 1 else 0
    var image by remember(url, lifetime) { mutableStateOf(AvatarImageLoader.peekBanner(url, IMAGE_WIDTH_PX)) }
    var failed by remember(url, lifetime) { mutableStateOf(false) }
    var fullscreen by remember(url, lifetime, initiallyRequested) { mutableStateOf(requestInitially) }
    LaunchedEffect(url, lifetime, attempt) {
        if (attempt == 0 || image != null) return@LaunchedEffect
        failed = false
        image =
            loadNostrEventImage(url, loadImage, requestInitially || explicitAttempts > 0) {
                isActive && AvatarImageLoader.currentCacheLifetime() == lifetime
            }
        failed = image == null
    }
    val viewDescription = stringResource(R.string.nostr_event_view_image)
    NostrImageLayout(
        presentation = NostrImagePresentation(image, failed, attempt),
        viewLabel = viewDescription,
        imageDescription = altText?.takeIf(String::isNotBlank) ?: viewDescription,
        compact = compact,
        onOpen = { fullscreen = true },
        onCopy = onCopy,
        onAction = {
            if (attempt == 0 && onRequestReaderImages != null) {
                onRequestReaderImages()
            }
            explicitAttempts++
        },
    )

    if (fullscreen) {
        image?.let { bitmap ->
            NostrFullscreenImage(bitmap = bitmap, onDismiss = {
                fullscreen = false
                onFullscreenDismiss?.invoke()
            })
        }
    }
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
    val attempt: Int,
) {
    val requested: Boolean get() = attempt > 0 || image != null
}

/** Keeps one visible state in the pane and makes the loaded bitmap itself the viewer action. */
@Composable
private fun NostrImageLayout(
    presentation: NostrImagePresentation,
    viewLabel: String,
    imageDescription: String,
    compact: Boolean,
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
    Box(
        Modifier.fillMaxWidth().nostrImageHeight(presentation, actionHeight, compact).then(copyAction),
        contentAlignment = Alignment.Center,
    ) {
        val bitmap = presentation.image
        when {
            bitmap != null ->
                Image(
                    bitmap = bitmap,
                    contentDescription = imageDescription,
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
            presentation.requested && !presentation.failed ->
                CircularProgressIndicator(color = LocalContentColor.current)
            presentation.failed ->
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        stringResource(R.string.nostr_event_image_failed),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    NostrImageAction(stringResource(R.string.retry), onAction)
                }
            else -> NostrImageAction(viewLabel, onAction)
        }
    }
}

/** Uses the image's own aspect ratio without adding space above or below the pixels. */
private fun Modifier.nostrImageHeight(
    presentation: NostrImagePresentation,
    actionHeight: Dp,
    compact: Boolean,
): Modifier =
    layout { measurable, constraints ->
        val bitmap = presentation.image
        val width = constraints.maxWidth.toDp()
        val height =
            when {
                !presentation.requested -> actionHeight
                compact -> maxOf(actionHeight, 96.dp)
                bitmap != null -> (width * (bitmap.height.toFloat() / bitmap.width)).coerceIn(48.dp, 240.dp)
                else -> (width / DEFAULT_ARTICLE_IMAGE_ASPECT).coerceIn(actionHeight, maxOf(actionHeight, 240.dp))
            }
        val heightPx = constraints.constrainHeight(height.roundToPx())
        val content = measurable.measure(constraints.copy(minHeight = heightPx, maxHeight = heightPx))
        layout(content.width, content.height) { content.placeRelative(0, 0) }
    }

/** Shares the text action styling between initial display and retry. */
@Composable
private fun NostrImageAction(
    label: String,
    onClick: () -> Unit,
) {
    TextButton(
        onClick = onClick,
        colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis)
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
