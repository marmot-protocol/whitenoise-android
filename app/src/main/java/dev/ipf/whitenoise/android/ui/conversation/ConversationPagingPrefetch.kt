package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.snapshotFlow
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationPagingOrigin
import dev.ipf.whitenoise.android.state.ConversationPagingTraceSection
import dev.ipf.whitenoise.android.state.isLoadingPage
import dev.ipf.whitenoise.android.state.markPagingEvent
import dev.ipf.whitenoise.android.state.parkFollowingWindowAt
import dev.ipf.whitenoise.android.state.returnParkedWindowToLatest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter

/**
 * Records stops independently of prefetch so a suspended page request cannot hide a stop.
 */
internal suspend fun collectPagingEdgeStops(
    listState: LazyListState,
    controller: ConversationController,
) {
    val edgeStops = PagingEdgeStopTracker()
    val pagingRows = ConversationPagingRows(controller)
    snapshotFlow {
        val visible = listState.layoutInfo.visibleItemsInfo
        val oldestAnchoredIndex = visible.lastOrNull { conversationAnchorMessageId(it.key) != null }?.index
        oldestAnchoredIndex to listState.isScrollInProgress
    }.collect { (oldestVisibleIndex, scrolling) ->
        val (liveRenderedSize, pendingAttachmentCount) = pagingRows.read(controller)
        if (liveRenderedSize == 0) return@collect
        val edgeListIndex =
            conversationTimelineListIndex(
                timelineIndex = 0,
                timelineSize = liveRenderedSize,
                trailingRowCount = controller.conversationTrailingRowCount(liveRenderedSize, pendingAttachmentCount),
            )
        if (edgeStops.observe(oldestVisibleIndex ?: -1, edgeListIndex, controller.hasMoreBefore, scrolling)) {
            markPagingEvent(ConversationPagingTraceSection.EDGE_STOP)
        }
    }
}

/**
 * Restores the newest part of the window after an unread jump shifts it toward older history, keeps MDK's window
 * following the latest while the reader sits on the newest message, and parks it at the reader's row once they settle
 * in history, so live arrivals never trim the rows they are reading (#4805). The decision is [newestEdgeRequest].
 */
internal suspend fun collectNewerPagingRequests(
    timelineViewport: ConversationTimelineViewport,
    controller: ConversationController,
    seededTailState: ConversationSeededTailState,
    scrollCoordinator: ConversationScrollCoordinator,
) {
    val pagingRows = ConversationPagingRows(controller)
    snapshotFlow {
        val anchored = seededTailState.initialTimelineAnchored.value
        newestEdgeRequest(timelineViewport, controller, anchored, scrollCoordinator, pagingRows)
    }.distinctUntilChanged()
        .collect { request ->
            when (request) {
                NewestEdgeRequest.NewerPage -> controller.loadNewerTimelinePage(ConversationPagingOrigin.AUTOMATIC)
                // Both wait for the window's lock, so each asks again under it whether the reader still wants it.
                is NewestEdgeRequest.ReturnToLatest ->
                    controller.returnParkedWindowToLatest(request.revision) {
                        newestMessageOnScreen(timelineViewport, controller, pagingRows)
                    }
                // Parks at the row it was asked for, and only if that is still the reader's newest row under the lock.
                is NewestEdgeRequest.Park ->
                    controller.parkFollowingWindowAt(request.target, request.revision) {
                        settledInHistory(scrollCoordinator, timelineViewport) &&
                            parkTarget(timelineViewport, controller) == request.target
                    }
                NewestEdgeRequest.None -> Unit
            }
        }
}

/**
 * Extends history before the reader reaches the oldest rows. The reversed list appends older
 * pages at the high-index end, where layout preserves the visible rows in the same measure pass.
 * The initial anchor is read inside the demand snapshot so it can wake a stationary viewport.
 */
internal suspend fun collectOlderPagingRequests(
    listState: LazyListState,
    controller: ConversationController,
    seededTailState: ConversationSeededTailState,
    scrollCoordinator: ConversationScrollCoordinator? = null,
) {
    val pagingRows = ConversationPagingRows(controller)
    olderPagingRequests {
        // The reversed list emits the older-loading row, the top error row and the top spacer
        // after the messages, so they hold the highest indexes — exactly the oldest end, and
        // exactly what is on screen when a page is due. Taking the last visible item would pick
        // one of those, resolve no anchor, and page unanchored: the bug this is meant to fix.
        val oldestVisible =
            listState.layoutInfo.visibleItemsInfo.lastOrNull { conversationAnchorMessageId(it.key) != null }
        // Observe the complete demand, including history flags and the initial anchor. A live
        // recovery may enable paging without changing visible keys or list geometry.
        val (liveRenderedSize, pendingAttachmentCount) = pagingRows.read(controller)
        val oldestMessageListIndex =
            conversationTimelineListIndex(
                timelineIndex = 0,
                timelineSize = liveRenderedSize,
                trailingRowCount = controller.conversationTrailingRowCount(liveRenderedSize, pendingAttachmentCount),
            )
        val automaticPaused =
            scrollCoordinator?.pausesAutomaticPaging == true ||
                controller.automaticPaging.pausedForExplicitNavigation
        ConversationOlderPagingDemand(
            anchorMessageId = conversationAnchorMessageId(oldestVisible?.key),
            oldestLoadedMessageId = controller.timeline.firstOrNull { !MessageProjector.isEdit(it.record) }?.id,
            prefetch =
                liveRenderedSize > 0 &&
                    !automaticPaused &&
                    shouldPrefetchOlder(
                        anchored = seededTailState.initialTimelineAnchored.value,
                        hasMoreBefore = controller.hasMoreBefore,
                        pageInFlight = controller.isLoadingPage,
                        olderPageBlocked =
                            controller.olderPageBlocked || controller.automaticOlderPagingBlocked,
                        oldestVisibleIndex = oldestVisible?.index ?: -1,
                        oldestMessageListIndex = oldestMessageListIndex,
                    ),
            recoveryGeneration = controller.olderPagingRecoveryGeneration,
        )
    }.collect { demand ->
        val edgeMessageId = controller.timeline.firstOrNull(::conversationTimelineRowVisible)?.id
        // MDK places a replacement relative to the window's anchor, so tell it which row the
        // reader is actually on before paging. Without this an upward page is placed against
        // whatever the read pointer last reported, which only ever moves towards newer
        // messages — the reason scrolling up could move the reading position.
        controller.loadOlder(demand.anchorMessageId, ConversationPagingOrigin.AUTOMATIC)
        recordOlderPageLanding(controller, listState, edgeMessageId)
    }
}

/** One edge request, including recovery that may have happened while the prior request suspended. */
internal data class ConversationOlderPagingDemand(
    val anchorMessageId: String?,
    val oldestLoadedMessageId: String?,
    val prefetch: Boolean,
    val recoveryGeneration: Long,
)

/** Keeps a fresh recovery ticket observable even if snapshotFlow conflates the intervening block. */
internal fun olderPagingRequests(readDemand: () -> ConversationOlderPagingDemand): Flow<ConversationOlderPagingDemand> =
    snapshotFlow(readDemand).filter { it.prefetch }

/**
 * The message a conversation list item key stands for, or null when the row is not an authoritative
 * message.
 *
 * Keys are the projected item ids, `msg:<hex>`. Only a real message id may be reported to MDK as the
 * window anchor — an optimistic row carries a local id the engine never issued, and headers and
 * dividers carry no message at all.
 */
internal fun conversationAnchorMessageId(key: Any?): String? =
    (key as? String)
        ?.let { id -> id.removePrefix(MESSAGE_KEY_PREFIX).takeIf { it != id } }
        ?.takeIf(::isMessageIdHex)

/** Whether [value] is a hex-encoded message id of the length MDK issues. */
private fun isMessageIdHex(value: String): Boolean {
    val sized = value.length == MESSAGE_ID_HEX_LENGTH
    return sized && value.all { char -> char in '0'..'9' || char in 'a'..'f' || char in 'A'..'F' }
}

/**
 * Whether the reader is close enough to the oldest loaded row to fetch the page behind it. Pages in
 * either direction are serialized, so [pageInFlight] covers both.
 *
 * [olderPageBlocked] holds the prefetch off after a page the engine never answered, or answered
 * without any older rows, so the retry is the reader's to make rather than something the effect
 * re-issues on every scroll frame or the moment the last page finished (#2727).
 */
internal fun shouldPrefetchOlder(
    anchored: Boolean,
    hasMoreBefore: Boolean,
    pageInFlight: Boolean,
    olderPageBlocked: Boolean,
    oldestVisibleIndex: Int,
    oldestMessageListIndex: Int,
): Boolean {
    val canPage = anchored && hasMoreBefore
    val idle = !pageInFlight && !olderPageBlocked
    val withinMargin =
        oldestVisibleIndex >= 0 &&
            oldestVisibleIndex >= oldestMessageListIndex - OLDER_PAGE_PREFETCH_ROWS
    return canPage && idle && withinMargin
}

/**
 * Whether the reader is close enough to the newest loaded row to fetch the page ahead of it.
 *
 * [newerPrefetchBlocked] is the forward counterpart of the older-page block (#2764): a send lands
 * the viewport on the newest edge, so a forward page the engine cannot answer would otherwise be
 * asked for again on every layout pass. The block releases as soon as any forward page advances,
 * and it never stands in the way of a deliberate newer-page navigation or retry.
 */
internal fun shouldPrefetchNewer(
    anchored: Boolean,
    hasMoreAfter: Boolean,
    pageInFlight: Boolean,
    newerPrefetchBlocked: Boolean,
    newestVisibleIndex: Int,
    newestEdgeIndex: Int,
): Boolean {
    val canPage = anchored && hasMoreAfter
    val idle = !pageInFlight && !newerPrefetchBlocked
    // Reversed list: the newest edge is the low-index end, so the lowest visible row approaches it.
    val withinMargin = newestVisibleIndex <= newestEdgeIndex + NEWER_PAGE_PREFETCH_ROWS - 1
    return canPage && idle && withinMargin
}

/** The slice a landed page is counted under, from how much runway the reader still had. */
internal fun pageLandingEvent(runwayRows: Int): String =
    if (runwayRows > 0) {
        ConversationPagingTraceSection.RUNWAY_KEPT
    } else {
        ConversationPagingTraceSection.EDGE_REACHED
    }

/**
 * Counts each time the list comes to rest on its oldest row while more history exists and no page is
 * on the way — the one state in which a reader can tell paging is happening. Entry is counted once;
 * layout passes that keep the reader parked there are not.
 */
internal class PagingEdgeStopTracker {
    private var stopped = false

    /** Returns true on the transition into a stop, so the caller records it exactly once. */
    fun observe(
        oldestVisibleIndex: Int,
        edgeListIndex: Int,
        hasMoreBefore: Boolean,
        scrolling: Boolean,
    ): Boolean {
        val atEdge = oldestVisibleIndex >= 0 && oldestVisibleIndex >= edgeListIndex
        val stoppedNow = atEdge && hasMoreBefore && !scrolling
        val entered = stoppedNow && !stopped
        stopped = stoppedNow
        return entered
    }
}

/**
 * Counts how a landed older page found the reader: with rows still to go before the row that was the
 * edge when the page was requested, or already on it. Nothing is counted unless rows older than that
 * edge are now held — the cap keeps the window's size flat once it is full, so size cannot be the
 * signal — and both rows are resolved by identity in the new timeline, because the layout the list
 * still reports predates the commit.
 */
internal fun recordOlderPageLanding(
    controller: ConversationController,
    listState: LazyListState,
    edgeItemKey: String?,
) {
    val runway = olderPageLandingRunway(controller, listState, edgeItemKey) ?: return
    markPagingEvent(pageLandingEvent(runway))
}

/** The runway a landed page left, or null when no older rows landed or the visible row is not a message. */
private fun olderPageLandingRunway(
    controller: ConversationController,
    listState: LazyListState,
    edgeItemKey: String?,
): Int? {
    val rendered = controller.timeline.filter(::conversationTimelineRowVisible)
    val edgeTimelineIndex = rendered.indexOfFirst { it.id == edgeItemKey }
    if (edgeItemKey == null || edgeTimelineIndex <= 0) return null
    val oldestVisibleKey =
        listState.layoutInfo.visibleItemsInfo
            .lastOrNull { conversationAnchorMessageId(it.key) != null }
            ?.key
    val visibleTimelineIndex = rendered.indexOfFirst { it.id == oldestVisibleKey }
    // The timeline runs oldest-first, so the rows between the reader and the old edge are the
    // difference of the two positions; negative once the reader is already past that edge.
    return if (visibleTimelineIndex < 0) null else visibleTimelineIndex - edgeTimelineIndex
}

/** Prefix of an ordinary message row's list key. */
private const val MESSAGE_KEY_PREFIX = "msg:"

/** Length of a hex-encoded message id. */
private const val MESSAGE_ID_HEX_LENGTH = 64
