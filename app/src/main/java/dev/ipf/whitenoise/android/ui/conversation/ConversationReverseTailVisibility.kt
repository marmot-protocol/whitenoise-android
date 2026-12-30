package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage

/**
 * Reverse-layout tail opens anchor at index 0 (the newest row), so the first authoritative tail page is already
 * at its physical end on the frame that measures it rather than burning an extra blank frame in the baseline
 * effect. The chat-list preview row alone never commits, so the newest message appears with its neighbors.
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
            controller.hasPublishedAuthoritativeTimeline &&
            controller.timeline.any(controller::isVisibleConversationRow)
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
 * authoritative page replacing the preview row, a collection inserting a new pending row, and a newer row or
 * pending membership arriving below the newest one while the reader follows the live tail, such as a catch-up
 * page published just after the entry committed. Each would otherwise keep the previous newest row at the bottom
 * until the append follow corrects it a frame or two later.
 *
 * Own pending sends keep their own pin. A live arrival needs an anchored, committed transcript, and the
 * coordinator only admits it while the reader follows the tail. Notification landing, search focus, unread
 * entry and saved-position restore still own their placement. The append follow still places a tall incoming
 * row at its reading start once its height is measured.
 */
@Composable
@Suppress("FunctionNaming")
internal fun RequestTailOnFirstMeasure(
    controller: ConversationController,
    coordinator: ConversationScrollCoordinator,
    seededTail: ConversationSeededTailState,
    tailIndex: Int,
    collection: AttachmentCollectionTimeline,
    renderedTimeline: List<TimelineMessage>,
) {
    val published = controller.hasPublishedAuthoritativeTimeline
    val handled = remember(controller, coordinator) { mutableStateOf(published) }
    val pendingRows = collection.pendingRows
    val observed = remember(coordinator) { mutableStateOf(pendingRows) }
    val newestTail = ConversationNewestTail(renderedTimeline.lastOrNull(), controller.pendingMembershipActivity?.id)
    val observedTail = remember(controller, coordinator) { mutableStateOf(newestTail) }
    val atLiveTail =
        (!seededTail.committed.value || seededTail.initialTimelineAnchored.value) && !controller.hasMoreAfterTimeline
    SideEffect {
        val firstAuthoritativePage = published && !handled.value
        if (firstAuthoritativePage) handled.value = true
        val seedHandoff = firstAuthoritativePage && !seededTail.committed.value
        val insertedPendingTail = atLiveTail && pendingRows.hasInsertedTailAfter(observed.value)
        observed.value = pendingRows
        val newerTail =
            seededTail.committed.value &&
                seededTail.initialTimelineAnchored.value &&
                !controller.hasMoreAfterTimeline &&
                newestTail.arrivedAfter(observedTail.value, renderedTimeline)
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

/** Keeps the newly inserted membership row visible after layout while the reader follows the live tail. */
@Composable
@Suppress("FunctionNaming")
internal fun PendingMembershipTailFollowEffect(
    controller: ConversationController,
    transcriptReadyToReveal: Boolean,
    coordinator: ConversationScrollCoordinator,
    resolveTailIndex: () -> Int,
) {
    LaunchedEffect(controller, controller.pendingMembershipActivity?.id, transcriptReadyToReveal) {
        if (controller.pendingMembershipActivity != null && transcriptReadyToReveal) {
            coordinator.followTailIfAllowed(
                resolveTailIndex = resolveTailIndex,
                reason = ConversationScrollReason.NewMessage,
            )
        }
    }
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
                !newest.isPendingSend &&
                timelineContainsPresentationIdFromTail(timeline, previousId)
        val membershipShown = pendingMembershipId != null && pendingMembershipId != previous.pendingMembershipId
        return appended || membershipShown
    }
}
