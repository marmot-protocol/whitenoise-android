package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.state.TimelineMessage

/**
 * The whole-timeline lookups batch selection reads, for one rendered timeline and its selectable entries.
 *
 * Each lookup is built the first time a selection, a selection drag or the drag's anchor check reads it, and then
 * kept for this pair. An arriving message makes a new index but builds none of them while nothing is selected or
 * dragged (#4944). The screen remembers one index per pair and reads it on the main thread only.
 */
internal class ConversationTimelineSelectionIndex(
    private val renderedTimeline: List<TimelineMessage>,
    projection: Lazy<Map<String, BatchMessageSelection>>,
) {
    /** Build the full action payloads only when a selection or drag needs them. */
    val selectableMessages: Map<String, BatchMessageSelection> by projection

    /** Row presentation ids, oldest first. */
    val orderedTimelineIds: List<String> by lazy(LazyThreadSafetyMode.NONE) {
        renderedTimeline.map { it.presentationId }
    }

    val timelineIdSet: Set<String> by lazy(LazyThreadSafetyMode.NONE) { orderedTimelineIds.toSet() }

    /** Selection entries keyed by row presentation id, for the rows a drag can select. */
    val timelineSelectionById: Map<String, BatchMessageSelection> by lazy(LazyThreadSafetyMode.NONE) {
        renderedTimeline
            .mapNotNull { item ->
                selectableMessages[item.record.messageIdHex]?.let { item.presentationId to it }
            }.toMap()
    }

    /** Presentation ids of the rows a drag can select. */
    val selectableTimelineIds: Set<String>
        get() = timelineSelectionById.keys

    /** Message ids of rendered rows that cannot join a batch; a selection drops them. */
    val invalidVisibleMessageIds: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
        renderedTimeline
            .asSequence()
            .map { it.record.messageIdHex }
            .filter { it.isNotBlank() && it !in selectableMessages }
            .toSet()
    }

    /** Rendered rows keyed by message id, for re-projecting a selected row against the media cache. */
    val visibleRowsByMessageId: Map<String, TimelineMessage> by lazy(LazyThreadSafetyMode.NONE) {
        renderedTimeline.associateBy { it.record.messageIdHex }
    }
}
