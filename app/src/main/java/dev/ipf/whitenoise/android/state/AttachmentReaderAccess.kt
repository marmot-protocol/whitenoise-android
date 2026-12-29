package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.AttachmentPlaintext

/**
 * Resolves an attachment for a reader that takes at most [maxBytes] of it. A larger retained file comes back as
 * [AttachmentPlaintext.Oversized] from its declared size, before any of it is copied to disk. Durable work, which
 * stages the whole file, is queued only when this device does not hold the file yet. File-backed consumers use
 * [downloadAttachmentSource], which always returns the whole file.
 */
@Suppress("MissingUseCall") // Caller owns and closes the returned AttachmentPlaintext.
internal suspend fun ConversationController.downloadBoundedAttachmentSource(
    messageIdHex: String,
    attachmentIndex: Int,
    reference: MediaAttachmentReferenceFfi,
    maxBytes: Long,
): AttachmentPlaintext {
    val account = boundAccountRef ?: error("no active account")
    return appState.downloadAttachmentPlaintextSource(
        request = attachmentSourceRequest(account, messageIdHex, attachmentIndex),
        reference = reference,
        nativeReadBudget = maxBytes,
        onCacheMiss = { enqueueInteractiveAttachmentDownload(messageIdHex, attachmentIndex, reference) },
    )
}

/** Whether a Retry of this attachment is still waiting for MarmotKit to accept it. */
internal fun ConversationController.isAttachmentRetryPending(
    messageIdHex: String,
    attachmentIndex: Int,
): Boolean {
    val request = attachmentTransferRequest(messageIdHex, attachmentIndex) ?: return false
    return request.cacheKey() in appState.attachmentUserActions.pendingRetries.value
}
