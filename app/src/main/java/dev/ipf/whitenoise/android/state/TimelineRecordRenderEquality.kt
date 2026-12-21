package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineReplyPreviewFfi
import dev.ipf.whitenoise.android.core.markdownDocumentsContentEqual

/**
 * Whether two timeline records would render the same bubble. Ephemeral observation and ordering
 * timestamps are ignored, while every user-visible projection participates.
 */
internal fun timelineRecordsRenderEqual(
    a: TimelineMessageRecordFfi,
    b: TimelineMessageRecordFfi,
): Boolean =
    timelineRecordEnvelopeEqual(a, b) &&
        timelineRecordBodyEqual(a, b) &&
        timelineRecordMetadataEqual(a, b)

/** Compares identity and routing fields that can change a bubble's ownership or reconciliation. */
private fun timelineRecordEnvelopeEqual(
    a: TimelineMessageRecordFfi,
    b: TimelineMessageRecordFfi,
): Boolean =
    a.messageIdHex == b.messageIdHex &&
        a.sourceMessageIdHex == b.sourceMessageIdHex &&
        a.clientToken == b.clientToken &&
        a.recipientConfirmed == b.recipientConfirmed &&
        a.direction == b.direction &&
        a.groupIdHex == b.groupIdHex &&
        a.sender == b.sender &&
        a.kind == b.kind

/** Compares primary message body, attachments, replies, polls, and stickers. */
private fun timelineRecordBodyEqual(
    a: TimelineMessageRecordFfi,
    b: TimelineMessageRecordFfi,
): Boolean =
    a.plaintext == b.plaintext &&
        markdownDocumentsContentEqual(a.contentTokens, b.contentTokens) &&
        a.tags == b.tags &&
        a.replyToMessageIdHex == b.replyToMessageIdHex &&
        replyPreviewsRenderEqual(a.replyPreview, b.replyPreview) &&
        a.mediaJson == b.mediaJson &&
        a.media == b.media &&
        a.poll == b.poll &&
        a.sticker == b.sticker

/** Compares projection-relevant status, edit, thread, agent, import, and retention metadata. */
private fun timelineRecordMetadataEqual(
    a: TimelineMessageRecordFfi,
    b: TimelineMessageRecordFfi,
): Boolean =
    timelineRecordStatusAndRetentionEqual(a, b) &&
        timelineRecordAnnotationsEqual(a, b)

/** Compares deletion, invalidation, retention, and reaction state between two records. */
private fun timelineRecordStatusAndRetentionEqual(
    a: TimelineMessageRecordFfi,
    b: TimelineMessageRecordFfi,
): Boolean =
    a.deleted == b.deleted &&
        a.deletionSource == b.deletionSource &&
        a.deletedByMessageIdHex == b.deletedByMessageIdHex &&
        a.invalidationStatus == b.invalidationStatus &&
        a.retentionSeconds == b.retentionSeconds &&
        a.retentionExpiresAt == b.retentionExpiresAt &&
        a.reactions == b.reactions

/** Compares edit, agent, thread, group-system, report, and import metadata between two records. */
private fun timelineRecordAnnotationsEqual(
    a: TimelineMessageRecordFfi,
    b: TimelineMessageRecordFfi,
): Boolean =
    a.edit == b.edit &&
        a.agentItem == b.agentItem &&
        a.agentItemFirstEventMissing == b.agentItemFirstEventMissing &&
        a.thread == b.thread &&
        a.groupSystem == b.groupSystem &&
        a.hasReports == b.hasReports &&
        a.importedFrom == b.importedFrom &&
        a.historyImportProvenance == b.historyImportProvenance

/** Compares quoted replies field by field, with their Markdown compared by content rather than array identity. */
private fun replyPreviewsRenderEqual(
    a: TimelineReplyPreviewFfi?,
    b: TimelineReplyPreviewFfi?,
): Boolean =
    a === b ||
        (
            a != null &&
                b != null &&
                markdownDocumentsContentEqual(a.contentTokens, b.contentTokens) &&
                a.copy(contentTokens = b.contentTokens) == b
        )
