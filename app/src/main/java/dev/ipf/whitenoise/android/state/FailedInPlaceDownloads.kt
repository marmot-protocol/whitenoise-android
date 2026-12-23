package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi

/**
 * Terminal transfer failures that only a deliberate Retry restarts. MarmotKit 0.25.0 reports an explicit download past
 * MDK's hard size ceiling as `FAILED`.
 */
private val FAILED_IN_PLACE_DOWNLOAD_STATES =
    setOf(AttachmentTransferStateFfi.FAILED, AttachmentTransferStateFfi.RETRY_EXHAUSTED)

/**
 * Runs [acquire] and, when the reader's explicit download ends in a terminal transfer failure, retires its in-place
 * download intent and durable interactive demand before rethrowing. Reopening the chat then keeps the failure visible
 * and never asks MDK again without a new tap. Automatic work, policy blocks, cancellations and storage parks keep
 * their intents. [priority] is read after the failure, since a tap can promote the acquisition while it runs.
 */
internal suspend fun <T> WhiteNoiseAppState.retiringFailedInPlaceDownload(
    request: AttachmentTransferRequest,
    priority: () -> AttachmentDownloadPriority,
    persistInteractiveIntent: Boolean,
    acquire: suspend () -> T,
): T =
    try {
        acquire()
    } catch (failure: NativeAttachmentTerminalException) {
        if (priority() == AttachmentDownloadPriority.Interactive && failure.state in FAILED_IN_PLACE_DOWNLOAD_STATES) {
            if (persistInteractiveIntent) clearInteractiveAttachmentDownloadIntent(request)
            attachmentOpens.retireFailedDownload(request)
        }
        throw failure
    }
