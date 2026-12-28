package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentCancellationState
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.NativeAttachmentProgress

/**
 * Bodies this device removed itself, from Manage storage or the Keep media window. A tap downloads them again while the
 * sender's copy is still available, so they invite that rather than reading as unavailable.
 */
internal val LOCALLY_REMOVED_PHASES =
    setOf(AttachmentTransferStateFfi.REMOVED, AttachmentTransferStateFfi.CLEANED_BY_SETTING)

/** Native transfer phases waiting for a slot, retry window, or resume rather than actively moving bytes. */
internal val WAITING_TRANSFER_PHASES =
    setOf(
        AttachmentTransferStateFfi.QUEUED,
        AttachmentTransferStateFfi.RETRY_SCHEDULED,
        AttachmentTransferStateFfi.PAUSED,
    )

private val UNAVAILABLE_PHASES =
    setOf(
        AttachmentTransferStateFfi.UNAVAILABLE,
        AttachmentTransferStateFfi.PREVIOUSLY_ACQUIRED_UNAVAILABLE,
        AttachmentTransferStateFfi.COMPLETED_UNRETAINED,
    )

/** Uses native phase names and real body bytes, without presenting ciphertext completion as a ready file. */
@Composable
internal fun nativeProgressDescription(
    progress: NativeAttachmentProgress?,
    host: AttachmentTransferState,
    untrustedSenderBlocked: Boolean = false,
    policyBlockReason: PolicyBlockReasonFfi? = null,
): String? =
    when (host) {
        AttachmentTransferState.Available -> null
        AttachmentTransferState.Cancelled -> stringResource(R.string.media_download_cancelled)
        AttachmentTransferState.StorageBlocked -> stringResource(R.string.media_storage_blocked_short)
        else -> nativePhaseOrActiveDescription(progress, host, untrustedSenderBlocked, policyBlockReason)
    }

/** Describes the live native phase, or the host's active transfer when MDK reports no phase. */
@Composable
private fun nativePhaseOrActiveDescription(
    progress: NativeAttachmentProgress?,
    host: AttachmentTransferState,
    untrustedSenderBlocked: Boolean,
    policyBlockReason: PolicyBlockReasonFfi?,
): String? {
    val policyBlock = effectiveFilePolicyBlock(progress, host, untrustedSenderBlocked, policyBlockReason)
    return when {
        policyBlock != null -> policyBlockDescription(policyBlock)
        progress?.phase == AttachmentTransferStateFfi.POLICY_BLOCKED ->
            stringResource(R.string.media_download_policy_blocked)
        progress?.phase in LOCALLY_REMOVED_PHASES -> stringResource(R.string.media_removed_download_again)
        progress?.phase in UNAVAILABLE_PHASES -> stringResource(R.string.media_attachment_unavailable)
        host == AttachmentTransferState.Failed || host == AttachmentTransferState.NotRetained -> null
        progress != null -> nativeActiveProgressDescription(progress)
        host == AttachmentTransferState.Resolving -> stringResource(R.string.media_preparing_attachment)
        host == AttachmentTransferState.Downloading -> stringResource(R.string.media_preparing_download)
        else -> null
    }
}

/**
 * Compact 1-line visible metadata for file cards, keeping full recovery prose in TalkBack [nativeProgressDescription].
 */
@Composable
@Suppress("LongParameterList") // Carries the exact file-card transfer, cancellation, open, and policy-block inputs.
internal fun compactFileTransferMetadata(
    progress: NativeAttachmentProgress?,
    host: AttachmentTransferState,
    cancellationState: AttachmentCancellationState,
    openPending: Boolean,
    fallbackTypeLabel: String,
    untrustedSenderBlocked: Boolean = false,
    policyBlockReason: PolicyBlockReasonFfi? = null,
): String =
    compactCancellationMetadata(cancellationState)
        ?: compactHostFileMetadata(
            progress,
            host,
            openPending,
            fallbackTypeLabel,
            untrustedSenderBlocked,
            policyBlockReason,
        )

@Composable
private fun compactCancellationMetadata(cancellationState: AttachmentCancellationState): String? =
    when (cancellationState) {
        AttachmentCancellationState.Pending -> stringResource(R.string.media_cancelling_short)
        AttachmentCancellationState.Unconfirmed -> stringResource(R.string.media_cancel_failed_short)
        AttachmentCancellationState.None -> null
    }

/** Builds compact file-card metadata from host transfer state, preferring an actionable policy-block label. */
@Composable
@Suppress("LongParameterList")
private fun compactHostFileMetadata(
    progress: NativeAttachmentProgress?,
    host: AttachmentTransferState,
    openPending: Boolean,
    fallbackTypeLabel: String,
    untrustedSenderBlocked: Boolean = false,
    policyBlockReason: PolicyBlockReasonFfi? = null,
): String =
    when (host) {
        AttachmentTransferState.Available ->
            if (openPending) stringResource(R.string.media_opening) else fallbackTypeLabel
        AttachmentTransferState.StorageBlocked -> stringResource(R.string.media_storage_blocked_short)
        AttachmentTransferState.Failed -> stringResource(R.string.media_tap_to_retry)
        AttachmentTransferState.Cancelled -> fallbackTypeLabel
        AttachmentTransferState.NotRetained ->
            compactRetainedFileMetadata(progress, host, untrustedSenderBlocked = false, policyBlockReason = null)
                ?: fallbackTypeLabel
        AttachmentTransferState.Remote ->
            compactRetainedFileMetadata(progress, host, untrustedSenderBlocked, policyBlockReason) ?: fallbackTypeLabel
        AttachmentTransferState.Resolving -> stringResource(R.string.media_preparing_attachment)
        AttachmentTransferState.Downloading ->
            progress?.let { compactActiveProgressLabel(it) } ?: stringResource(R.string.media_downloading)
    }

/** Builds compact file-card metadata for a retained automatic policy block, or null when none applies. */
@Composable
private fun compactRetainedFileMetadata(
    progress: NativeAttachmentProgress?,
    host: AttachmentTransferState,
    untrustedSenderBlocked: Boolean = false,
    policyBlockReason: PolicyBlockReasonFfi? = null,
): String? {
    val policyBlock =
        effectiveFilePolicyBlock(
            progress = progress,
            host = host,
            untrustedSenderBlocked = untrustedSenderBlocked,
            policyBlockReason = policyBlockReason,
        )
    return when {
        policyBlock != null -> compactPolicyBlockLabel(policyBlock)
        progress?.phase in LOCALLY_REMOVED_PHASES -> stringResource(R.string.media_removed_short)
        progress?.phase in UNAVAILABLE_PHASES -> stringResource(R.string.media_unavailable_short)
        else -> null
    }
}

/**
 * Compact visible caption for single visual media tiles; returns null when the circular glyph already communicates
 * state.
 */
@Composable
internal fun compactTileTransferCaption(transfer: TileTransfer): String? {
    val policyBlock = transfer.policyBlock
    return when {
        transfer.cancellation == AttachmentCancellationState.Unconfirmed ->
            stringResource(R.string.media_cancel_failed_short)
        transfer.storageBlocked -> stringResource(R.string.media_storage_blocked_short)
        policyBlock != null -> compactPolicyBlockLabel(policyBlock)
        transfer.active && transfer.progress?.phase == AttachmentTransferStateFfi.DOWNLOADING ->
            formatDownloadingBytes(transfer.progress)
        else -> null
    }
}

/** Active native phases describe acquisition independently of the host's plaintext materialization. */
@Composable
private fun nativeActiveProgressDescription(progress: NativeAttachmentProgress): String? =
    when (progress.phase) {
        AttachmentTransferStateFfi.READY -> stringResource(R.string.media_preparing_attachment)
        AttachmentTransferStateFfi.QUEUED -> stringResource(R.string.media_download_queued)
        AttachmentTransferStateFfi.DOWNLOADING -> formatDownloadingBytes(progress)
        AttachmentTransferStateFfi.VERIFYING_CIPHERTEXT,
        AttachmentTransferStateFfi.VERIFYING_PLAINTEXT,
        -> stringResource(R.string.media_verifying_download)
        AttachmentTransferStateFfi.DECRYPTING -> stringResource(R.string.media_decrypting_download)
        AttachmentTransferStateFfi.RETRY_SCHEDULED -> stringResource(R.string.media_download_retry_scheduled)
        AttachmentTransferStateFfi.PAUSED -> stringResource(R.string.media_download_paused)
        else -> null
    }

/** Collapses internal verification/decryption phases into concise visible labels for narrow file metadata rows. */
@Composable
private fun compactActiveProgressLabel(progress: NativeAttachmentProgress): String? =
    when (progress.phase) {
        AttachmentTransferStateFfi.QUEUED -> stringResource(R.string.media_queued_short)
        AttachmentTransferStateFfi.DOWNLOADING -> formatDownloadingBytes(progress)
        AttachmentTransferStateFfi.RETRY_SCHEDULED -> stringResource(R.string.media_retrying_short)
        AttachmentTransferStateFfi.PAUSED -> stringResource(R.string.media_paused_short)
        AttachmentTransferStateFfi.READY,
        AttachmentTransferStateFfi.VERIFYING_CIPHERTEXT,
        AttachmentTransferStateFfi.VERIFYING_PLAINTEXT,
        AttachmentTransferStateFfi.DECRYPTING,
        -> stringResource(R.string.media_downloading)
        else -> null
    }

@Composable
private fun formatDownloadingBytes(progress: NativeAttachmentProgress): String {
    val locale = LocalConfiguration.current.locales[0]
    return if (progress.fraction != null) {
        stringResource(
            R.string.media_download_body_known,
            formatAttachmentProgressSize(progress.received, locale),
            formatAttachmentProgressSize(requireNotNull(progress.total), locale),
        )
    } else {
        stringResource(
            R.string.media_download_body_unknown,
            formatAttachmentProgressSize(progress.received, locale),
        )
    }
}
