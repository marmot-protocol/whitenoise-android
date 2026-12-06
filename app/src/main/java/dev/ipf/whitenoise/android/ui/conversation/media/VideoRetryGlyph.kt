package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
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
 * The play disc's 48 dp target. While [retry] is set, a failed send or playback owns the disc: the whole target runs
 * it and reads as a button labelled [retryLabel]. Otherwise a tap runs [onOpen], as the disc's glyph describes.
 */
internal fun Modifier.videoDiscTarget(
    press: MutableInteractionSource,
    retry: (() -> Unit)?,
    retryLabel: String,
    onLongPress: () -> Unit,
    onOpen: () -> Unit,
): Modifier =
    shapedTouchTarget(
        press,
        role = Role.Button.takeIf { retry != null },
        onClickLabel = retryLabel.takeIf { retry != null },
        onLongClick = onLongPress,
        onClick = retry ?: onOpen,
    )
