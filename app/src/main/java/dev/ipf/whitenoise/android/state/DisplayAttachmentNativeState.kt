package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi

/** Reads MDK's current retention phase without materializing an original or using a conversation-memoized answer. */
internal suspend fun ConversationController.displayAttachmentNativeState(
    messageIdHex: String,
    attachmentIndex: Int,
): AttachmentTransferStateFfi? {
    val request = attachmentTransferRequest(messageIdHex, attachmentIndex) ?: return null
    val target =
        appState.resolveNativeAttachmentTarget(
            request.copy(sourceMessageIdHex = nativeAttachmentSourceId(messageIdHex)),
        )
    return target?.let { appState.nativeAttachmentState(request.copy(sourceMessageIdHex = it.sourceMessageIdHex)) }
}

/** Confirms native original availability using metadata only, including while a thumbnail is already displayed. */
internal suspend fun ConversationController.hasDisplayAttachmentOriginal(
    messageIdHex: String,
    attachmentIndex: Int,
): Boolean {
    if (hasCachedAttachment(messageIdHex, attachmentIndex)) return true
    val request = attachmentTransferRequest(messageIdHex, attachmentIndex)
    return request?.let {
        runCatchingCancellable {
            appState.hasNativeAttachment(it.copy(sourceMessageIdHex = nativeAttachmentSourceId(messageIdHex)))
        }.getOrDefault(false)
    } ?: false
}
