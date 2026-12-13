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
 * Places the newest row on the measure that installs the first authoritative page while seeded tail alignment is
 * still pending. Stable-key retention would otherwise keep a painted seed first visible when the page brings a newer
 * row, so [conversationReverseTailVisibilityCommitted] would hide the transcript until the baseline effect scrolls.
 * A page that was already published when the screen opened needs no handoff.
 */
@Composable
@Suppress("FunctionNaming")
internal fun RequestSeedHandoffTailOnFirstMeasure(
    controller: ConversationController,
    coordinator: ConversationScrollCoordinator,
    seededTail: ConversationSeededTailState,
    tailIndex: Int,
) {
    val published = controller.hasPublishedAuthoritativeTimeline
    val handled = remember(controller, coordinator) { mutableStateOf(published) }
    SideEffect {
        if (!published || handled.value) return@SideEffect
        handled.value = true
        // Opens that never anchor the tail immediately start committed, so this is pending seeded alignment only.
        if (!seededTail.committed.value) {
            coordinator.requestNewestTailOnNextMeasure(tailIndex, replacesPlacedReadingStart = false)
        }
    }
}
