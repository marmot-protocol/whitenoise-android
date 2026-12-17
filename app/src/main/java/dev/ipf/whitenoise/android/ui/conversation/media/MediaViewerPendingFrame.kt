package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale

/**
 * Shows useful local pixels before viewer-resolution decode, falling back to real loading/error states. A page
 * that is [tooLarge] to preview keeps its thumbnail or thumbhash underneath the explanation and offers no Retry.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun BoxScope.MediaViewerPendingFrame(
    cachedThumbnail: ImageBitmap?,
    thumbhashImage: ImageBitmap?,
    displayName: String,
    failed: Boolean,
    onRetry: () -> Unit,
    tooLarge: Boolean = false,
    onPlayAnimation: (() -> Unit)? = null,
    animationPlayLoading: Boolean = false,
    animationPlayFailed: Boolean = false,
    transfer: TileTransfer? = null,
) {
    val activeTransfer = transfer?.takeIf { it.visible }
    when {
        failed -> MediaViewerLoadFailed(onRetry, Modifier.align(Alignment.Center))
        animationPlayLoading -> {
            MediaViewerUnderlayImage(cachedThumbnail ?: thumbhashImage, contentDescription = null)
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center),
                color = MaterialTheme.colorScheme.onBackground,
            )
        }
        tooLarge -> {
            MediaViewerUnderlayImage(cachedThumbnail ?: thumbhashImage, contentDescription = null)
            MediaViewerTooLargeToPreview(
                modifier = Modifier.align(Alignment.Center),
                onPlay = onPlayAnimation,
                playFailed = animationPlayFailed,
            )
        }
        else -> {
            MediaViewerUnderlayImage(
                image = cachedThumbnail ?: thumbhashImage,
                contentDescription = if (cachedThumbnail != null) displayName else null,
            )
            if (activeTransfer != null) {
                TileTransferControl(
                    transfer = activeTransfer,
                    onRetry = onRetry,
                    modifier = Modifier.align(Alignment.Center),
                    showCaption = true,
                )
            } else if (cachedThumbnail == null && thumbhashImage == null) {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center),
                    color = MaterialTheme.colorScheme.onBackground,
                )
            }
        }
    }
}

@Composable
@Suppress("FunctionNaming")
private fun MediaViewerUnderlayImage(
    image: ImageBitmap?,
    contentDescription: String?,
) {
    if (image != null) {
        Image(
            bitmap = image,
            contentDescription = contentDescription,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Fit,
        )
    }
}
