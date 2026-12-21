package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi

/** Starts the native Retry shared by the chat card and a file library tap. */
internal fun WhiteNoiseAppState.startAttachmentDownloadRetry(
    request: AttachmentTransferRequest,
    onAccepted: () -> Unit,
    onFailure: (Throwable) -> Unit,
): Boolean =
    attachmentUserActions.retry(
        key = request.cacheKey(),
        admit = { requestAttachmentRetry(request) },
        onAccepted = {
            acknowledgeAttachmentRetry(request)
            onAccepted()
        },
        onFailure = onFailure,
    )

/** Readmits a locally removed library document for a tap whose owner and Cancel ticket are current. */
internal suspend fun ConversationController.readmitRemovedLibraryDocument(
    messageIdHex: String,
    attachmentIndex: Int,
    ticket: Long,
): Boolean {
    val request =
        attachmentTransferRequest(messageIdHex, attachmentIndex)
            ?.copy(sourceMessageIdHex = nativeAttachmentSourceId(messageIdHex)) ?: return false
    val key = request.cacheKey()
    if (!ownsRetainedForegroundPresentation || !appState.attachmentUserActions.admissible(key, ticket)) return false
    return appState.awaitAttachmentDownloadAdmission(request) &&
        ownsRetainedForegroundPresentation &&
        appState.attachmentUserActions.admissible(key, ticket)
}

/** Waits for explicit readmission before the library joins acquisition for the document. */
private suspend fun WhiteNoiseAppState.awaitAttachmentDownloadAdmission(request: AttachmentTransferRequest): Boolean =
    attachmentUserActions.retryAndAwait(
        key = request.cacheKey(),
        admit = { requestAttachmentRetry(request) },
        onAccepted = { acknowledgeAttachmentRetry(request) },
    )

/** Retries a file library download once if native demand refuses a locally removed source. */
internal suspend fun retryRemovedLibraryDownload(
    fetch: suspend () -> Unit,
    readmit: suspend () -> Boolean,
) {
    try {
        fetch()
    } catch (failure: NativeAttachmentTerminalException) {
        if (failure.state != AttachmentTransferStateFfi.REMOVED &&
            failure.state != AttachmentTransferStateFfi.CLEANED_BY_SETTING
        ) {
            throw failure
        }
        if (readmit()) fetch()
    }
}
