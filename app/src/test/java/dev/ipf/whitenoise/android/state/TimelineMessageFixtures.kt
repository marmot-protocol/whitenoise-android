package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi

/** A row the engine projected: canonical, with an id that outlives the window. */
internal fun projectedTimelineMessage(record: AppMessageRecordFfi): TimelineMessage {
    val projected = projectedRecordFor(record)
    return localTimelineMessage(record).copy(projected = projected)
}

/** An optimistic send: local only, synthetic id. */
internal fun localTimelineMessage(record: AppMessageRecordFfi): TimelineMessage =
    TimelineMessage(
        id = "msg:${record.messageIdHex}",
        record = record,
        status = MessageStatus.Received,
        timelineOrder = record.recordedAt,
    )

/** Builds a received plain-text message record with the given id and recorded time. */
internal fun timelineAppMessage(
    id: String,
    recordedAt: ULong = 1uL,
): AppMessageRecordFfi =
    stateBMessageRecord().copy(
        messageIdHex = id,
        direction = "received",
        groupIdHex = "g",
        sender = "s",
        plaintext = "Text $id.",
        contentTokens = emptyMarkdown(),
        recordedAt = recordedAt,
        receivedAt = recordedAt,
    )

/** Projects an app message record into the equivalent timeline message record. */
private fun projectedRecordFor(record: AppMessageRecordFfi): TimelineMessageRecordFfi =
    stateBTimelineRecord().copy(
        messageIdHex = record.messageIdHex,
        sourceMessageIdHex = record.messageIdHex,
        direction = record.direction,
        groupIdHex = record.groupIdHex,
        sender = record.sender,
        plaintext = record.plaintext,
        contentTokens = emptyMarkdown(),
        kind = record.kind,
        timelineAt = record.recordedAt,
        receivedAt = record.receivedAt,
        sourceEpoch = record.sourceEpoch,
    )

private fun emptyMarkdown(): MarkdownDocumentFfi = stateBMarkdown()
