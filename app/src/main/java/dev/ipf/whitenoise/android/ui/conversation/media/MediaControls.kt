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
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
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
    icon: androidx.compose.ui.graphics.vector.ImageVector,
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

/** Retries a failed attachment transfer and re-requests its download once the engine accepts. */
internal fun retryAttachmentDownload(
    controller: ConversationController,
    messageIdHex: String,
    attachmentIndex: Int,
    onFailure: (Throwable?) -> Unit,
) {
    controller.retryAttachmentTransfer(
        messageIdHex,
        attachmentIndex,
        onAccepted = { controller.requestAttachmentDownload(messageIdHex, attachmentIndex) },
        onFailure = onFailure,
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
