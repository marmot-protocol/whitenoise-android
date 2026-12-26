package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationPageLoad
import dev.ipf.whitenoise.android.state.PagingOrigin
import dev.ipf.whitenoise.android.state.awaitPageInFlight
import dev.ipf.whitenoise.android.state.ensureWindowFollowsLatest
import dev.ipf.whitenoise.android.state.isLoadingPage
import dev.ipf.whitenoise.android.state.loadNewerPageInternal
import dev.ipf.whitenoise.android.state.returnToLatestWindow

/**
 * Whether a window that already holds the newest message should return to the latest.
 *
 * MDK adds new rows only to a window that follows the latest. One opened at the first unread message, or moved by
 * paging, holds them back and reports more after until it is told to return. A reader on the newest message would
 * then see their own send and every arrival held back for a newer-page round trip, with Jump to newest offered over
 * it (#4805). With no more after, the parked window already ends at the newest message, so returning brings no other
 * rows. MDK may answer with fewer of them, and the timeline keeps the ones before. The newest message must be on
 * screen: a reader in history keeps the parked window, whose oldest rows a live window would trim as new ones arrive.
 */
internal fun shouldReturnToLatestWindow(
    anchored: Boolean,
    hasMoreAfter: Boolean,
    pageInFlight: Boolean,
    windowFollowsLatest: Boolean,
    newestMessageVisible: Boolean,
): Boolean = anchored && !hasMoreAfter && !pageInFlight && !windowFollowsLatest && newestMessageVisible

/**
 * Whether a window that follows the latest should park at the reader's row. The read observer only ever advances, so
 * leaving the newest message reports nothing, and a live window trims its oldest rows as new ones arrive, which can
 * take the rows the reader is in (#4805). Only a reader settled in history parks it: a new row's first frame, before
 * the tail follower catches up, also hides the newest message for a moment.
 */
internal fun shouldParkFollowingWindow(
    anchored: Boolean,
    pageInFlight: Boolean,
    windowFollowsLatest: Boolean,
    readingHistory: Boolean,
    newestMessageVisible: Boolean,
): Boolean = anchored && !pageInFlight && windowFollowsLatest && readingHistory && !newestMessageVisible

/** What the newest edge of the transcript asks of MDK's window. */
internal sealed interface NewestEdgeRequest {
    /** Nothing to fetch or move. */
    data object None : NewestEdgeRequest

    /** Fetch newer rows from this window's ordered raw slice, even if no visible row changed. */
    data class NewerPage(
        val pageMessageIds: List<String>,
        val recoveryGeneration: Long,
        val windowGeneration: String? = null,
    ) : NewestEdgeRequest

    /** Return the parked window at [revision] to the latest, so new rows join it live. */
    data class ReturnToLatest(
        val revision: ConversationWindowRevisionFfi?,
    ) : NewestEdgeRequest

    /**
     * Park the window at [revision], which follows the latest, on [target], the reader's newest visible row. Parking
     * waits for a settled reader, so keying by the row too asks once per place the reader settles, and a park skipped
     * because the reader settled elsewhere while it waited is asked again for the new row.
     */
    data class Park(
        val revision: ConversationWindowRevisionFfi?,
        val target: String,
    ) : NewestEdgeRequest
}

/** Explicit scroll reasons whose active jump pauses automatic prefetch and window parking (#5784). */
private val AUTOMATIC_PAGING_PAUSE_REASONS =
    setOf(
        ConversationScrollReason.JumpToNewest,
        ConversationScrollReason.Send,
        ConversationScrollReason.Mention,
        ConversationScrollReason.Reply,
        ConversationScrollReason.Search,
        ConversationScrollReason.FocusMessage,
    )

/** True while an explicit jump owns the transcript and automatic prefetch or parking should stand down. */
internal val ConversationScrollCoordinator.pausesAutomaticPaging: Boolean
    get() = (mode as? ConversationScrollMode.ProgrammaticJump)?.reason in AUTOMATIC_PAGING_PAUSE_REASONS

/**
 * Reads the newest edge's geometry, the window's state and the reader's scroll intent together and says what they ask
 * of the window. Paging newer comes first. Returning and parking wait until the list has measured the current rows: a
 * layout still showing the previous window can put that window's newest row where this one's is not.
 */
internal fun newestEdgeRequest(
    timelineViewport: ConversationTimelineViewport,
    controller: ConversationController,
    anchored: Boolean,
    scrollCoordinator: ConversationScrollCoordinator,
    pagingRows: ConversationPagingRows,
): NewestEdgeRequest? {
    if (scrollCoordinator.pausesAutomaticPaging || controller.automaticPaging.pausedForExplicitNavigation) {
        return NewestEdgeRequest.None
    }
    val pageInFlight = controller.isLoadingPage
    val (renderedSize, pendingAttachmentCount) = pagingRows.read(controller)
    val trailingRowCount = controller.conversationTrailingRowCount(renderedSize, pendingAttachmentCount)
    val hasMoreAfter = controller.hasMoreAfterTimeline
    val prefetchBlocked = controller.automaticNewerPagingBlocked
    if (controller.awaitingNewerPagingLayout(anchored, timelineViewport, trailingRowCount)) return null
    val (newestVisibleIndex, newestEdgeIndex) = newestEdgeGeometry(timelineViewport, renderedSize, trailingRowCount)
    val newestMessageVisible = newestVisibleIndex <= newestEdgeIndex
    val frame = controller.window.frame
    return when {
        shouldPrefetchNewer(
            anchored = anchored,
            hasMoreAfter = hasMoreAfter,
            pageInFlight = pageInFlight,
            newerPrefetchBlocked = prefetchBlocked,
            newestVisibleIndex = newestVisibleIndex,
            newestEdgeIndex = newestEdgeIndex,
        ) ->
            NewestEdgeRequest.NewerPage(
                pageMessageIds = controller.window.pageMessageIds,
                recoveryGeneration = controller.automaticPaging.newer.recoveryGeneration,
                windowGeneration = frame?.revision?.generation,
            )
        !timelineViewport.hasMeasuredTimeline(controller.timeline, trailingRowCount) -> NewestEdgeRequest.None
        shouldReturnToLatestWindow(
            anchored = anchored,
            hasMoreAfter = controller.hasMoreAfterTimeline,
            pageInFlight = pageInFlight,
            windowFollowsLatest = controller.window.followsLatest,
            newestMessageVisible = newestMessageVisible,
        ) ->
            // Keyed by revision: a return that did not happen is asked again once a newer window arrives.
            NewestEdgeRequest.ReturnToLatest(frame?.revision)
        shouldParkFollowingWindow(
            anchored = anchored,
            pageInFlight = pageInFlight,
            windowFollowsLatest = frame?.anchor?.kind == ConversationAnchorKindFfi.LATEST,
            readingHistory = settledInHistory(scrollCoordinator, timelineViewport),
            newestMessageVisible = newestMessageVisible,
        ) ->
            parkTarget(timelineViewport, controller)?.let { NewestEdgeRequest.Park(frame?.revision, it) }
                ?: NewestEdgeRequest.None
        else -> NewestEdgeRequest.None
    }
}

/**
 * Whether the reader has settled in history. A gesture enters reading mode as the finger lands and settles only once
 * its fling comes to rest, so neither a drag nor the frame between release and fling counts; any other scroll still
 * moving the transcript does not count either.
 */
internal fun settledInHistory(
    scrollCoordinator: ConversationScrollCoordinator,
    timelineViewport: ConversationTimelineViewport,
): Boolean =
    scrollCoordinator.mode is ConversationScrollMode.ReadingHistory &&
        !scrollCoordinator.userGestureInProgress &&
        !timelineViewport.scrollInProgress

/**
 * The MDK message id of the newest visible row the window can anchor on. A confirmed send keeps its local list key,
 * so each key resolves through [retainedIdFor] to its row's retained message id; rows without one are skipped.
 */
internal fun newestVisibleRetainedMessageId(
    keys: List<Any?>,
    retainedIdFor: (String) -> String?,
): String? = keys.firstNotNullOfOrNull { key -> (key as? String)?.let(retainedIdFor) }

/**
 * The reader's newest visible row the window can park on, resolved through the timeline rows to its retained MDK
 * message id; null while no such row is on screen, so a park is asked for only once there is something to anchor.
 */
internal fun parkTarget(
    timelineViewport: ConversationTimelineViewport,
    controller: ConversationController,
): String? {
    val rows = controller.timeline.associateBy { it.presentationId }
    val keys = timelineViewport.readingLayoutInfo().visibleItemsInfo.map { it.key }
    return newestVisibleRetainedMessageId(keys) { key ->
        rows[key]?.record?.messageIdHex?.takeIf(controller::retainsTimelineRecord)
    }
}

/**
 * The lowest list index on screen and the newest message's list index, read together. An edit-only page has no
 * message-backed tail yet, so its newest edge is the rows below it, which keeps forward paging available.
 */
private fun newestEdgeGeometry(
    timelineViewport: ConversationTimelineViewport,
    renderedSize: Int,
    trailingRowCount: Int,
): Pair<Int, Int> {
    val newestEdgeIndex = conversationTimelineTailListIndex(renderedSize, trailingRowCount) ?: trailingRowCount
    val newestVisibleIndex =
        timelineViewport
            .readingLayoutInfo()
            .visibleItemsInfo
            .firstOrNull()
            ?.index ?: Int.MAX_VALUE
    return newestVisibleIndex to newestEdgeIndex
}

/** Whether the newest message is on screen now, as a waiting return to the latest checks before it moves the window. */
internal fun newestMessageOnScreen(
    timelineViewport: ConversationTimelineViewport,
    controller: ConversationController,
    pagingRows: ConversationPagingRows,
): Boolean {
    val (renderedSize, pendingAttachmentCount) = pagingRows.read(controller)
    val trailingRowCount = controller.conversationTrailingRowCount(renderedSize, pendingAttachmentCount)
    val (visible, edge) = newestEdgeGeometry(timelineViewport, renderedSize, trailingRowCount)
    return visible <= edge
}

/**
 * Brings the transcript to its physical newest edge for Jump to newest, a landing's return to the newest and a send's
 * reveal, paging newer from [origin] when it must. A page already in flight is waited out rather than read as a
 * finished one, so the tap that asked still reaches the edge (#4863). The walk pages, returns the window or waits again
 * only while [stillWanted] holds, rechecked under the window guard before each return, so a reader who took over keeps
 * the window where it is.
 */
internal suspend fun ConversationController.loadToNewestEdge(
    origin: PagingOrigin = PagingOrigin.EXPLICIT,
    stillWanted: () -> Boolean = { true },
    warmEventCards: Boolean = true,
): Boolean = walkToNewestEdge(newestEdgePaging(origin, warmEventCards), stillWanted)

/**
 * Places the loaded edge before waiting for a page or park. When newer messages sit outside the loaded window,
 * requests the latest window right away without waiting for an in-flight automatic page's post-command work or
 * blocking on event-card warming, then still reconciles any page or park that finishes behind it (#5763).
 */
@Suppress("ReturnCount") // The ready edge, failed load, and measured edge have distinct outcomes.
internal suspend fun ConversationController.placeNewestEdge(
    viewport: ConversationTimelineViewport,
    place: suspend () -> Unit,
): Boolean {
    if (hasMoreAfterTimeline && !loadToNewestEdge(warmEventCards = false)) return false
    val placed =
        !hasMoreAfterTimeline &&
            viewport.awaitTimelineLayout { timeline } &&
            !hasMoreAfterTimeline
    if (placed) place()
    awaitPageInFlight()
    // The guarded return also waits for a native park, which does not set the paging flag.
    // A window with newer pages uses the existing bounded walk, which takes the same guard first.
    if (!hasMoreAfterTimeline) ensureWindowFollowsLatest(warmEventCards = false)
    // A replacement or a page finishing behind us may move the edge while earlier work was in flight.
    repeat(2) {
        if (hasMoreAfterTimeline && !loadToNewestEdge(warmEventCards = false)) return false
        if (!viewport.awaitTimelineLayout { timeline }) return false
        if (!hasMoreAfterTimeline) {
            if (!placed || !viewport.isAtNaturalTail) place()
            return true
        }
    }
    return false
}

private fun ConversationController.newestEdgePaging(
    origin: PagingOrigin,
    warmEventCards: Boolean,
): NewestEdgePaging =
    object : NewestEdgePaging {
        override val hasMoreAfter: Boolean get() = hasMoreAfterTimeline

        override suspend fun loadNewerPage(): Boolean {
            val outcome = loadNewerPageInternal(origin, warmEventCards = warmEventCards)
            return outcome == ConversationPageLoad.ADVANCED
        }

        override suspend fun returnToLatest(stillWanted: () -> Boolean): Boolean =
            returnToLatestWindow(
                stillWanted = stillWanted,
                warmEventCards = warmEventCards,
            )

        override suspend fun awaitPageInFlight(): Boolean = this@newestEdgePaging.awaitPageInFlight()
    }
