package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi

/** Uses a per-attachment Retry guard unless a file-card gesture shares the viewer delivery fence. */
internal fun AttachmentOpenCoordinator.retryActionGuard(
    cacheKey: String,
    fenceAcrossAttachments: Boolean,
): () -> Boolean =
    if (fenceAcrossAttachments) {
        val token = beginUserAction()
        val check: () -> Boolean = { isCurrentUserAction(token) }
        check
    } else {
        val action = beginRetryAction(cacheKey)
        val check: () -> Boolean = { isCurrentRetryAction(action) }
        check
    }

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
    if (!ownsRetainedForegroundPresentation) return false
    return appState.awaitAttachmentDownloadAdmission(request, ticket) &&
        ownsRetainedForegroundPresentation &&
        appState.attachmentUserActions.admissible(key, ticket)
}

/** Waits for explicit readmission before the library joins acquisition for the document. */
private suspend fun WhiteNoiseAppState.awaitAttachmentDownloadAdmission(
    request: AttachmentTransferRequest,
    ticket: Long,
): Boolean =
    attachmentUserActions.retryAndAwait(
        key = request.cacheKey(),
        ticket = ticket,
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
