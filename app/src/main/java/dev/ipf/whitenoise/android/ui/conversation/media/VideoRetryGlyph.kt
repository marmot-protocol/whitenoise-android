package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.shapedPressFeedback
import dev.ipf.whitenoise.android.ui.common.shapedTouchTarget

/**
 * The retry glyph on a failed video disc. It only labels the failure, "Upload failed" for a send and "Video couldn't
 * load" otherwise: the disc's own 48 dp target takes the tap, so the failure has one Retry action.
 */
@Composable
@Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.
internal fun VideoRetryGlyph(uploadFailed: Boolean) {
    Icon(
        painterResource(R.drawable.ic_refresh),
        contentDescription = stringResource(if (uploadFailed) R.string.media_upload_failed else R.string.video_failed),
        modifier = Modifier.size(28.dp),
    )
}

/**
 * The play disc: a 48 dp target around the 44 dp disc, which draws the press highlight on its own circle and shows
 * [glyph] at its centre. While [retry] is set, a failed send or playback owns the disc: the whole target runs it and
 * reads as a Retry button. Otherwise a tap runs [onOpen], as the disc's glyph describes.
 */
@Composable
@Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.
internal fun VideoPlayDisc(
    retry: (() -> Unit)?,
    onLongPress: () -> Unit,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    glyph: @Composable BoxScope.() -> Unit,
) {
    val press = remember { MutableInteractionSource() }
    Box(
        modifier =
            modifier.shapedTouchTarget(
                press,
                role = Role.Button.takeIf { retry != null },
                onClickLabel = stringResource(R.string.retry).takeIf { retry != null },
                onLongClick = onLongPress,
                onClick = retry ?: onOpen,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = VIDEO_PLAY_DISC_ALPHA),
            contentColor = MaterialTheme.colorScheme.inverseOnSurface,
            shape = CircleShape,
            modifier = Modifier.size(VIDEO_PLAY_DISC_SIZE),
        ) {
            Box(Modifier.shapedPressFeedback(press, CircleShape), contentAlignment = Alignment.Center, content = glyph)
        }
    }
}

/** Shared poster, thumbhash fallback, and empty surface backdrop for single and album video tiles. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun VideoPosterBackdrop(
    poster: ImageBitmap?,
    thumbhashImage: ImageBitmap?,
    messageIdHex: String,
    attachmentIndex: Int,
    sourceEpoch: ULong,
    gridTile: Boolean = false,
) {
    when {
        poster != null ->
            Image(
                bitmap = poster,
                contentDescription = stringResource(R.string.reply_media_video),
                contentScale = ContentScale.Crop,
                modifier =
                    Modifier.fillMaxSize().mediaViewerThumbnail(
                        messageIdHex,
                        attachmentIndex,
                        sourceEpoch,
                        gridTile = gridTile,
                    ),
            )
        thumbhashImage != null ->
            Image(
                bitmap = thumbhashImage,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        else -> Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface))
    }
}

/** Bottom-end duration badge shared by single video bubbles and album video tiles. */
@Suppress("FunctionNaming")
@Composable
internal fun VideoDurationChip(
    durationMs: Long,
    modifier: Modifier = Modifier,
) {
    if (durationMs <= 0L) return
    Surface(
        color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = VIDEO_DURATION_CHIP_ALPHA),
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        shape = MaterialTheme.shapes.extraSmall,
        modifier = modifier.padding(VIDEO_DURATION_CHIP_INSET),
    ) {
        Text(
            formatVoiceTime(durationMs.toInt()),
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
        )
    }
}

private val VIDEO_DURATION_CHIP_INSET = 6.dp
