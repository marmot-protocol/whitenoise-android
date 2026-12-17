package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSaveOutcome

internal data class MessageAttachmentSaveSummary(
    val savedCount: Int,
    val totalCount: Int,
    val firstFailure: Throwable? = null,
) {
    val outcome: MessageAttachmentSaveOutcome
        get() = MessageAttachmentSaveOutcome.from(savedCount, totalCount)

    companion object {
        val Empty = MessageAttachmentSaveSummary(savedCount = 0, totalCount = 0)
    }
}

internal fun aggregateMessageAttachmentSaveSummaries(summaries: Iterable<MessageAttachmentSaveSummary>) =
    summaries.fold(MessageAttachmentSaveSummary.Empty) { aggregate, summary ->
        MessageAttachmentSaveSummary(
            savedCount = aggregate.savedCount + summary.savedCount,
            totalCount = aggregate.totalCount + summary.totalCount,
            firstFailure = preferSubstantiveSaveFailure(aggregate.firstFailure, summary.firstFailure),
        )
    }

/**
 * Prefers a substantive save failure over user picker cancellation so mixed failed batches never mask a provider
 * error behind "Save cancelled".
 */
internal fun preferSubstantiveSaveFailure(
    current: Throwable?,
    candidate: Throwable?,
): Throwable? =
    when {
        candidate == null -> current
        current == null -> candidate
        current is DocumentDestinationCancelledException && candidate !is DocumentDestinationCancelledException ->
            candidate
        else -> current
    }
