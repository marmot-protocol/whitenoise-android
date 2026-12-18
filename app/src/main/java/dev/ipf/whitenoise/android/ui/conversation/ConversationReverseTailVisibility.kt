package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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

/**
 * Places a new tail before stable-key retention can leave it under the visible message. This covers the first
 * authoritative page replacing a painted seed and a collection inserting a new pending row while following the tail.
 */
@Composable
@Suppress("FunctionNaming")
internal fun RequestTailOnFirstMeasure(
    controller: ConversationController,
    coordinator: ConversationScrollCoordinator,
    seededTail: ConversationSeededTailState,
    tailIndex: Int,
    collection: AttachmentCollectionTimeline,
) {
    val published = controller.hasPublishedAuthoritativeTimeline
    val handled = remember(controller, coordinator) { mutableStateOf(published) }
    val pendingRows = collection.pendingRows
    val observed = remember(coordinator) { mutableStateOf(pendingRows) }
    val atLiveTail =
        (!seededTail.committed.value || seededTail.initialTimelineAnchored.value) && !controller.hasMoreAfterTimeline
    SideEffect {
        val firstAuthoritativePage = published && !handled.value
        if (firstAuthoritativePage) handled.value = true
        val seedHandoff = firstAuthoritativePage && !seededTail.committed.value
        val insertedPendingTail = atLiveTail && pendingRows.hasInsertedTailAfter(observed.value)
        observed.value = pendingRows
        if (seedHandoff || insertedPendingTail) {
            coordinator.requestNewestTailOnNextMeasure(tailIndex, replacesPlacedReadingStart = false)
        }
    }
}

/** Ordinary removal or updates to an already visible pending row leave the placement alone. */
private fun List<PendingCollectionRow>.hasInsertedTailAfter(previous: List<PendingCollectionRow>): Boolean {
    val tail = lastOrNull()?.key ?: return false
    return previous.lastOrNull()?.key != tail && previous.none { it.key == tail }
}
