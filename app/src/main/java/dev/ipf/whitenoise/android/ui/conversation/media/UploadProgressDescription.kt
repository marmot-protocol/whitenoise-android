package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.FileUploadPhase
import dev.ipf.whitenoise.android.state.FileUploadProgress

/** TalkBack names the current step, with a byte count only when MDK supplied its total. */
@Composable
internal fun uploadProgressDescription(progress: FileUploadProgress): String {
    if (progress.ringFraction == null) return uploadProgressLabel(progress)
    val locale = LocalConfiguration.current.locales[0]
    val handled = formatAttachmentProgressSize(progress.phaseBytes.toULong(), locale)
    val total = formatAttachmentProgressSize(progress.totalBytes.toULong(), locale)
    return when (progress.phase) {
        FileUploadPhase.PREPARING -> stringResource(R.string.media_upload_preparing_body, handled, total)
        FileUploadPhase.ENCRYPTING -> stringResource(R.string.media_upload_encrypting_body, handled, total)
        FileUploadPhase.UPLOADING -> stringResource(R.string.media_upload_body_known, handled, total)
        FileUploadPhase.MIRRORING -> stringResource(R.string.media_upload_mirroring_body, handled, total)
        FileUploadPhase.RETRYING, FileUploadPhase.FINISHING -> uploadProgressLabel(progress)
    }
}

/** Keep the card's short metadata line in sync with the step spoken by TalkBack. */
@Composable
internal fun uploadProgressLabel(progress: FileUploadProgress): String =
    when (progress.phase) {
        FileUploadPhase.PREPARING -> stringResource(R.string.media_upload_preparing)
        FileUploadPhase.ENCRYPTING -> stringResource(R.string.media_upload_encrypting)
        FileUploadPhase.RETRYING -> stringResource(R.string.media_retrying_short)
        FileUploadPhase.MIRRORING -> stringResource(R.string.media_upload_mirroring)
        FileUploadPhase.FINISHING -> stringResource(R.string.media_upload_finishing)
        FileUploadPhase.UPLOADING ->
            if (progress.totalBytes > 0L) {
                val locale = LocalConfiguration.current.locales[0]
                stringResource(
                    R.string.media_upload_bytes,
                    formatAttachmentProgressSize(progress.phaseBytes.toULong(), locale),
                    formatAttachmentProgressSize(progress.totalBytes.toULong(), locale),
                )
            } else {
                stringResource(R.string.media_uploading)
            }
    }

/** Zero bytes on a new attempt is determinate. A pause or an unknown total has no fraction. */
internal val FileUploadProgress.ringFraction: Float?
    get() =
        when {
            totalBytes <= 0L || phase == FileUploadPhase.RETRYING || phase == FileUploadPhase.FINISHING -> null
            else -> (phaseBytes.toDouble() / totalBytes).coerceIn(0.0, 1.0).toFloat()
        }

/**
 * Follows the byte progress of [messageIdHex]'s pending single-file send while [active]. The returned
 * reader is read by the ring and label that draw it, so only they recompose as bytes move. It reads null
 * for albums, for sends held in memory, and once the message is no longer pending.
 */
@Composable
internal fun rememberPendingUploadProgress(
    controller: ConversationController,
    messageIdHex: String,
    active: Boolean,
): () -> FileUploadProgress? {
    val progress =
        remember(controller, messageIdHex, active) {
            if (active) controller.pendingUploadProgress(messageIdHex) else null
        }
    // A reused bubble must never paint the previous chat's bytes, even before collection restarts.
    val state: State<FileUploadProgress?>? = key(progress) { progress?.collectAsStateWithLifecycle() }
    return remember(state) { { state?.value } }
}
