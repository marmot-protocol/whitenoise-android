package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.retryAttachmentTransfer
import dev.ipf.whitenoise.android.ui.theme.ScrimAlpha

internal enum class OpenAttachmentResult {
    Opened,
    DestinationNotVisible,
    InstallPermissionRequired,
    InstallPermissionDenied,
    InstallPermissionUnavailable,
    InstallUnsupported,
    InvalidPackage,
    MissingArtifact,
    NoInstaller,
    NoHandler,
    SaveOnly,
    SecurityFailure,
    Error,
}

/**
 * Circular tap target overlaid on a media bubble. Used for both the
 * "tap to download" affordance (download arrow) and the "tap to retry"
 * affordance (refresh arrow) so the receiver-side bubble feels like a
 * polished media-message card instead of a flat icon-label stack.
 *
 * Renders as a ~52dp opaque scrim circle with a centered icon — works
 * over a blurred thumbhash placeholder or a plain surface tint without
 * fighting the background.
 */
@Composable
internal fun MediaCircleAction(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = Color.Black.copy(alpha = ScrimAlpha.AFFORDANCE),
        contentColor = Color.White,
        modifier = modifier.size(52.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                modifier = Modifier.size(26.dp),
            )
        }
    }
}

/** The Retry button of a load that failed. It names storage when a lack of free space stopped the load. */
@Composable
internal fun MediaRetryAction(
    storageFailed: Boolean,
    onRetry: () -> Unit,
) {
    MediaCircleAction(
        icon = ImageVector.vectorResource(R.drawable.ic_refresh),
        contentDescription =
            stringResource(if (storageFailed) R.string.media_storage_blocked else R.string.media_tap_to_retry),
        onClick = onRetry,
    )
}

/** Centered scrim and upload spinner shared by album photo and video tiles while an upload is in flight. */
@Suppress("FunctionNaming")
@Composable
internal fun MediaTileUploadingScrim(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.background(Color.Black.copy(alpha = ScrimAlpha.FAINT)),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(28.dp),
            strokeWidth = 2.5.dp,
            color = Color.White,
        )
    }
}

/**
 * Requests the download the user tapped. Only an open chat keeps the request. Shared media covers the chat, so the
 * tapped tile loads the file itself.
 */
internal fun requestAttachmentDownload(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    load: ImageLoadState,
) {
    if (!controller.requestAttachmentDownload(messageIdHex, attachmentIndex)) load.loadForReader()
}

/** Retries an image transfer and requests the download again once the engine accepts the retry. */
internal fun retryAttachmentDownload(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    load: ImageLoadState,
) {
    controller.retryAttachmentTransfer(
        messageIdHex,
        attachmentIndex,
        onAccepted = { requestAttachmentDownload(controller, messageIdHex, attachmentIndex, load) },
        onFailure = load.markFailed,
    )
}

/** Builds a single-attachment viewer open request for standalone image and video bubbles. */
internal fun singleAttachmentViewerOpenRequest(
    record: AppMessageRecordFfi,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
): ConversationMediaViewerOpenRequest =
    ConversationMediaViewerOpenRequest(
        messageIdHex = record.messageIdHex,
        attachments = listOf(IndexedValue(attachmentIndex, reference)),
        tappedAttachmentIndex = attachmentIndex,
        sender = record.sender,
        recordedAt = record.recordedAt,
        mine = mine,
    )
