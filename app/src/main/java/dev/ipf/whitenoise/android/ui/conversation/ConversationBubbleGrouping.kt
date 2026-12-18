package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.core.AgentOperationProjector
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.TimelineRowKind
import dev.ipf.whitenoise.android.core.timelineRowKind
import dev.ipf.whitenoise.android.state.TimelineMessage

/** The relationship between two neighboring timeline rows that can affect bubble spacing. */
internal enum class ConversationBubbleGrouping {
    NoAdjacentBubble,
    SameRun,
    NewRun,
}

/** Whether adjacent timeline items participate in one visible message-bubble sender run. */
internal fun conversationBubbleRowsShareSenderRun(
    first: TimelineMessage,
    second: TimelineMessage,
    streamingDebugEnabled: Boolean,
    deletedMessageIds: Set<String>,
): Boolean =
    conversationBubbleBoundary(first, second, streamingDebugEnabled, deletedMessageIds) ==
        ConversationBubbleGrouping.SameRun

/** Classifies adjacent bubbles using the same sender run for spacing and sender attribution. */
internal fun conversationBubbleBoundary(
    older: TimelineMessage?,
    newer: TimelineMessage,
    streamingDebugEnabled: Boolean,
    deletedMessageIds: Set<String>,
): ConversationBubbleGrouping =
    when {
        older == null ||
            !timelineItemRendersAsConversationBubble(older, streamingDebugEnabled, deletedMessageIds) ||
            !timelineItemRendersAsConversationBubble(newer, streamingDebugEnabled, deletedMessageIds) ->
            ConversationBubbleGrouping.NoAdjacentBubble
        GroupProjector.messagesShareTranscriptSenderRun(
            firstSender = older.record.sender,
            firstRecordedAt = older.record.recordedAt,
            secondSender = newer.record.sender,
            secondRecordedAt = newer.record.recordedAt,
            sameDay = !differentDay(older.record.recordedAt, newer.record.recordedAt),
        ) -> ConversationBubbleGrouping.SameRun
        else -> ConversationBubbleGrouping.NewRun
    }

/** Classifies rows that participate in adjacent sender grouping as message bubbles. */
private fun timelineItemRendersAsConversationBubble(
    item: TimelineMessage,
    streamingDebugEnabled: Boolean,
    deletedMessageIds: Set<String>,
): Boolean =
    when (timelineRowKind(item.record, streamingDebugEnabled, inThread = item.projected?.thread != null)) {
        TimelineRowKind.Bubble -> true
        TimelineRowKind.AgentOperation ->
            !shouldRenderDedicatedAgentOperationRow(
                projectedDeleted = item.projected?.deleted == true,
                optimisticallyDeleted = MessageProjector.isDeleted(item.record.messageIdHex, deletedMessageIds),
                invalidated = item.projected?.invalidationStatus != null,
            ) ||
                AgentOperationProjector.project(item.record) == null
        // An agent's items join its sender run; a session start is a centred divider outside it.
        TimelineRowKind.AgentItem -> item.projected?.agentItem?.itemType != AGENT_SESSION_ITEM_TYPE
        TimelineRowKind.GroupSystem,
        TimelineRowKind.DebugRow,
        TimelineRowKind.UnsupportedEvent,
        -> false
    }

private const val AGENT_SESSION_ITEM_TYPE = "session"
