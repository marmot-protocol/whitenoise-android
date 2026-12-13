package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.lazy.LazyListState
import dev.ipf.whitenoise.android.state.ConversationController

/**
 * Reverse-layout tail opens anchor at index 0 (the newest row), so a seeded row or newly-published
 * authoritative tail page is already at its physical end on the frame that measures it rather than
 * burning an extra blank frame in the baseline effect.
 */
@Suppress("LongParameterList")
internal fun conversationReverseTailVisibilityCommitted(
    controller: ConversationController,
    initialTimelineAnchored: Boolean,
    anchorTailImmediately: Boolean,
    seededTailAlignmentCommitted: Boolean,
    timelineViewport: ConversationTimelineViewport,
    listState: LazyListState,
): Boolean {
    val reverseTailReady =
        anchorTailImmediately &&
            (controller.initialTimelineSeedActive || controller.hasPublishedAuthoritativeTimeline) &&
            controller.timeline.any(::conversationTimelineRowVisible)
    val anchoredForPaint = initialTimelineAnchored || reverseTailReady
    val tailPending = anchoredForPaint && anchorTailImmediately && !seededTailAlignmentCommitted
    return conversationTranscriptVisibilityCommitted(
        initialTimelineAnchored = anchoredForPaint,
        anchorTailImmediately = anchorTailImmediately,
        seededTailAlignmentCommitted = seededTailAlignmentCommitted,
        viewportMeasured = tailPending && timelineViewport.readingLayoutInfo().viewportSize.height > 0,
        canScrollTowardNewest = tailPending && listState.canScrollBackward,
    )
}
