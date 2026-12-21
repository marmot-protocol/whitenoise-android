package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage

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
        viewportMeasured = tailPending && timelineViewport.readingHeightPx() > 0,
        canScrollTowardNewest = tailPending && listState.canScrollBackward,
    )
}

/**
 * Places a new tail before stable-key retention can leave it under the visible message. This covers the first
 * authoritative page replacing a painted seed, a collection inserting a new pending row, and a newer row or
 * pending membership arriving below the newest one while the reader follows the live tail, such as a catch-up
 * page published just after the entry committed. Each would otherwise keep the previous newest row at the bottom
 * until the append follow corrects it a frame or two later.
 *
 * Own pending sends keep their own pin. Notification landing, search focus, unread entry and saved-position
 * restores never seed the tail, so they are not at the live tail here, and the coordinator refuses the request
 * whenever the reader is not following the tail. An incoming row taller than the viewport is pinned like any
 * other, then the append follow still moves it to its reading start.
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
    val timeline = controller.timeline
    val newest = timeline.lastOrNull(::conversationTimelineRowVisible)
    val newestTail = ConversationNewestTail(newest, controller.pendingMembershipActivity?.id)
    val observedTail = remember(controller, coordinator) { mutableStateOf(newestTail) }
    val atLiveTail =
        (!seededTail.committed.value || seededTail.initialTimelineAnchored.value) && !controller.hasMoreAfterTimeline
    SideEffect {
        val firstAuthoritativePage = published && !handled.value
        if (firstAuthoritativePage) handled.value = true
        val seedHandoff = firstAuthoritativePage && !seededTail.committed.value
        val insertedPendingTail = atLiveTail && pendingRows.hasInsertedTailAfter(observed.value)
        observed.value = pendingRows
        val newerTail = atLiveTail && newestTail.arrivedAfter(observedTail.value, timeline)
        observedTail.value = newestTail
        if (seedHandoff || insertedPendingTail || newerTail) {
            coordinator.requestNewestTailOnNextMeasure(tailIndex, replacesPlacedReadingStart = false)
        }
    }
}

/** Ordinary removal or updates to an already visible pending row leave the placement alone. */
private fun List<PendingCollectionRow>.hasInsertedTailAfter(previous: List<PendingCollectionRow>): Boolean {
    val tail = lastOrNull()?.key ?: return false
    return previous.lastOrNull()?.key != tail && previous.none { it.key == tail }
}

/** The rows that sit at the reversed list's origin: the newest visible timeline row and any pending membership row. */
internal data class ConversationNewestTail(
    val newest: TimelineMessage?,
    val pendingMembershipId: String?,
) {
    /**
     * True when this tail adds a row below [previous]: a newer timeline row while the previous newest is still
     * present, which excludes an older-page trim or a replaced window, or a newly shown pending membership row.
     * A pending own send is left to the accepted-send pin, which waits for its route and capsule.
     */
    fun arrivedAfter(
        previous: ConversationNewestTail,
        timeline: List<TimelineMessage>,
    ): Boolean {
        val previousId = previous.newest?.presentationId
        val newestId = newest?.presentationId
        val appended =
            previousId != null &&
                newestId != null &&
                newestId != previousId &&
                newest?.isPendingSend != true &&
                timelineContainsPresentationIdFromTail(timeline, previousId)
        val membershipShown = pendingMembershipId != null && pendingMembershipId != previous.pendingMembershipId
        return appended || membershipShown
    }
}
