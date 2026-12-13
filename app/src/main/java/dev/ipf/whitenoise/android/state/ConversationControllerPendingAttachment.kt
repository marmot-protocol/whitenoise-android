package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.whitenoise.android.core.MessageProjector

/** Builds the optimistic pending record that carries staged attachments until the send confirms. */
internal suspend fun ConversationController.pendingAttachmentRecord(
    tempId: String,
    caption: String?,
    attachments: List<PendingAttachment>,
    now: ULong,
    replyTarget: String?,
): AppMessageRecordFfi {
    val name = if (attachments.size == 1) attachments.first().fileName else "${attachments.size} attachments"
    val body = caption ?: "📎 $name"
    return AppMessageRecordFfi(
        invalidated = false,
        messageIdHex = tempId,
        direction = "sent",
        groupIdHex = group.groupIdHex,
        sender = conversationAccountIdHex ?: "",
        plaintext = body,
        contentTokens = markdownParser(body),
        kind = 9uL,
        tags =
            attachments.map { MessageTagFfi(listOf("_media_pending", it.fileName, it.mediaType)) } +
                replyTarget?.let { listOf(MessageProjector.eventTag(it), MessageProjector.quoteTag(it)) }.orEmpty(),
        sourceEpoch = null,
        retentionSeconds = null,
        retentionExpiresAt = null,
        recordedAt = now,
        receivedAt = now,
        sticker = null,
    )
}

/** Builds the failed-send row shown for a media item whose attempt did not reach MDK. */
internal fun failedMediaItem(
    key: String,
    record: AppMessageRecordFfi,
    order: ULong,
    pending: TimelineMessage?,
): TimelineMessage =
    pending?.copy(status = MessageStatus.Failed)
        ?: TimelineMessage(key, record, MessageStatus.Failed, timelineOrder = order)

/** The pending rows already make the collection visible when its native sends start. */
internal fun ConversationController.registerVisibleCollectionHandoff(
    operationId: String,
    startedAtElapsedMs: Long,
) {
    outboundVisibleHostAttempts.register(
        operationId,
        appState.beginHostPerformance(HostPerformanceOperationFfi.OUTBOUND_MESSAGE_VISIBLE, startedAtElapsedMs),
    )
}
