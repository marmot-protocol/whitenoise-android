package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.state.PendingAttachment
import kotlin.math.abs

/**
 * Whether the conversation top bar should render a members-count subtitle.
 *
 * The top bar must not show group copy until the initial roster has loaded, and
 * a just-created DM gets one extra grace state: while its nameless roster is
 * still 0/1 members, keep the DM presentation instead of flashing "Just you" or
 * "1 member" before the peer row hydrates. If that one-member DM state stalls,
 * keep it quiet for this open session and let a later reopen re-evaluate from
 * live roster state (#998).
 */
internal fun shouldShowConversationMembersSubtitle(
    membersLoaded: Boolean,
    openedAsDmHint: Boolean,
    groupName: String,
    memberCount: Int,
): Boolean =
    membersLoaded &&
        !GroupProjector.isDm(memberCount, groupName) &&
        !(openedAsDmHint && GroupProjector.isUnnamed(groupName) && memberCount < 2)

/** Freezes transition consumers immediately and through the retained terminal-frame hold. */
internal fun conversationRoutePresentationShouldFreeze(
    routeTransitionInProgress: Boolean,
    retainedPresentationFreeze: Boolean,
): Boolean = routeTransitionInProgress || retainedPresentationFreeze

/** UI-only scroll anchor for a conversation the user left while reading history. */
internal data class ConversationScrollSnapshot(
    val firstVisibleItemIndex: Int,
    val firstVisibleItemScrollOffset: Int,
    val anchorItemId: String? = null,
    val anchorMessageIdHex: String? = null,
)

/** Whether saved history may own this open instead of the first-unread anchor. */
internal fun shouldRestoreConversationScrollSnapshot(
    focusMessageId: String?,
    justCreated: Boolean,
    notificationOpenRequestId: Long,
    entryUnreadCount: Int,
): Boolean =
    focusMessageId == null &&
        !justCreated &&
        notificationOpenRequestId == 0L &&
        entryUnreadCount <= 0

/** Names a saved scroll position by both account and conversation to prevent cross-account reuse. */
internal fun conversationScrollKey(
    accountRef: String?,
    groupIdHex: String,
): String = "${accountRef.orEmpty()}\u0000$groupIdHex"

/**
 * Snapshot to persist when leaving a conversation. Returns null when the reader
 * was at/near the bottom so the normal unread/newest anchor runs on re-entry.
 */
internal fun conversationScrollSnapshotOnLeave(
    firstVisibleItemIndex: Int,
    firstVisibleItemScrollOffset: Int,
    nearBottom: Boolean,
    anchorItemId: String? = null,
    anchorMessageIdHex: String? = null,
): ConversationScrollSnapshot? =
    if (nearBottom) {
        null
    } else {
        ConversationScrollSnapshot(
            firstVisibleItemIndex = firstVisibleItemIndex,
            firstVisibleItemScrollOffset = firstVisibleItemScrollOffset,
            anchorItemId = anchorItemId,
            anchorMessageIdHex = anchorMessageIdHex,
        )
    }

/** Resolves a saved logical row after current structural headers, falling back to its legacy index. */
internal fun conversationScrollRestoreListIndex(
    snapshot: ConversationScrollSnapshot,
    renderedItemIds: List<String>,
    renderedMessageIds: List<String> = emptyList(),
    trailingRowCount: Int = 0,
): Int {
    val anchorIndex =
        snapshot.anchorMessageIdHex
            ?.takeIf { it.isNotBlank() }
            ?.let(renderedMessageIds::indexOf)
            ?.takeIf { it >= 0 }
            ?: snapshot.anchorItemId
                ?.let(renderedItemIds::indexOf)
                ?.takeIf { it >= 0 }
            ?: -1
    return if (anchorIndex >= 0) {
        conversationTimelineListIndex(
            timelineIndex = anchorIndex,
            timelineSize = renderedItemIds.size,
            trailingRowCount = trailingRowCount,
        )
    } else {
        snapshot.firstVisibleItemIndex
    }
}

/**
 * One visual pick's read: the prepared [attachment], or why there is none. [videoMetadataRefused] marks a video whose
 * private metadata could not be removed, which is refused rather than sent with its original bytes (#3376).
 */
internal data class ImageAttachmentReadOutcome(
    val attachment: PendingAttachment?,
    val overflowed: Boolean = false,
    val storageUnavailable: Boolean = false,
    val videoMetadataRefused: Boolean = false,
)

// Start the next 50-row history page halfway through the current page. Four rows was too little
// runway for a fast fling: the reader could reach the bounded edge, stop on it, and then resume only
// after the window arrived.
internal const val OLDER_PAGE_PREFETCH_ROWS = 25

// The same half-page of runway towards newer messages. Four rows meant a reader flinging back down
// after an unread-anchor or reply jump reached the newest loaded row before the next page arrived.
internal const val NEWER_PAGE_PREFETCH_ROWS = 25

// How many pages already in flight one jump waits out before it gives the tap back (#4863).
internal const val CONVERSATION_TAIL_BUSY_WAITS = 3

/**
 * Restore a bounded timeline to its physical newest edge before a jump-to-bottom.
 * A live window can return there directly; legacy pagers fall back to walking
 * forward and stop on the first no-progress result without imposing an arbitrary
 * history-size limit on legitimate conversations.
 *
 * A page already in flight answers no progress without trying, so [awaitPageInFlight]
 * tells that busy answer apart from a finished page: it waits for the page and is true
 * when one was running, and the walk then asks the window that page left to return to
 * the latest (#4863). Only [CONVERSATION_TAIL_BUSY_WAITS] such waits run per walk.
 * `formal/conversation-window` models this walk, and `NewestEdgeWalkModelCoverageTest` replays it.
 */
internal suspend fun loadConversationTimelineToNewest(
    hasMoreAfter: () -> Boolean,
    loadNewer: suspend () -> Boolean,
    returnToLatest: suspend () -> Boolean = { false },
    awaitPageInFlight: suspend () -> Boolean = { false },
): Boolean {
    if (returnToLatest() && !hasMoreAfter()) return true
    var busyWaits = 0
    var returned = false
    while (!returned && hasMoreAfter()) {
        if (!loadNewer()) {
            if (busyWaits++ == CONVERSATION_TAIL_BUSY_WAITS || !awaitPageInFlight()) break
            returned = returnToLatest() && !hasMoreAfter()
        }
    }
    val reachedNewest = !hasMoreAfter()
    if (reachedNewest && !returned) returnToLatest()
    return reachedNewest
}

/**
 * Shared definition of "user is at (or near) the newest message". Used both
 * by the auto-scroll LaunchedEffect (issue #59) and the jump-to-newest FAB
 * so they can't disagree on the threshold.
 */
internal fun isNearBottom(
    listState: LazyListState,
    timelineSize: Int,
    trailingRowCount: Int = 0,
    timelineViewport: ConversationTimelineViewport? = null,
): Boolean {
    // The transcript is reversed, so history lies toward higher indices and the
    // newest edge is exhausted when the list can no longer scroll backward.
    if (!listState.canScrollBackward) return true
    val tailTimelineIndex =
        conversationTimelineTailListIndex(
            timelineSize = timelineSize,
            trailingRowCount = trailingRowCount,
        )
            ?: return true
    // Check the FIRST visible item, not the last — the reversed list lays its
    // lowest index against the composer, and that stays truthful when the
    // viewport shrinks under the keyboard and fewer rows fit.
    val layoutInfo = (timelineViewport?.readingLayoutInfo() ?: listState.layoutInfo)
    val newestVisible = layoutInfo.visibleItemsInfo.firstOrNull() ?: return false
    if (newestVisible.index < tailTimelineIndex) return true
    if (newestVisible.index > tailTimelineIndex) return false

    // A normal tail row counts as near-bottom as soon as any part is visible,
    // preserving the existing one-row threshold. For an oversized row, keep
    // only a small no-flicker zone near the real tail; a full viewport delays
    // the FAB until too much of an expanded message has already scrolled away.
    val viewportHeight = layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset
    if (newestVisible.size <= viewportHeight) return true
    // Reversed offsets grow upward, so the newest row hides below the clear
    // bottom edge exactly as far as its offset falls under the viewport start.
    val tailDistanceFromViewport = layoutInfo.viewportStartOffset - newestVisible.offset
    val oversizedTailThreshold = viewportHeight / 4
    return tailDistanceFromViewport <= oversizedTailThreshold
}

/**
 * True when the target row has settled at the usable transcript top.
 *
 * Reversed offsets grow upward, so a row's top edge is its offset plus its
 * height and the transcript's top is the viewport's end offset.
 */
internal fun isConversationItemTopAligned(
    listState: LazyListState,
    targetIndex: Int,
    tolerancePx: Int = 1,
    timelineViewport: ConversationTimelineViewport? = null,
): Boolean {
    val layoutInfo = (timelineViewport?.readingLayoutInfo() ?: listState.layoutInfo)
    val target = layoutInfo.visibleItemsInfo.firstOrNull { it.index == targetIndex } ?: return false
    return abs((target.offset + target.size) - layoutInfo.viewportEndOffset) <= tolerancePx.coerceAtLeast(0)
}

/**
 * Scroll-backed near-bottom flag for the conversation timeline. Keyed on the
 * rendered timeline size so async hydration cannot capture an initial zero in
 * the derived-state closure (issue #1253).
 */
@Composable
internal fun rememberConversationNearBottom(
    listState: LazyListState,
    renderedTimelineSize: Int,
    trailingRowCount: Int = 0,
    timelineViewport: ConversationTimelineViewport? = null,
): Boolean {
    val state = rememberConversationNearBottomState(listState, renderedTimelineSize, trailingRowCount, timelineViewport)
    return state.value
}

/**
 * The near-bottom flag as state, so the screen can hand it to the controls that show it without reading it: a
 * scroll across the newest edge then recomposes those controls, not the whole conversation.
 */
@Composable
internal fun rememberConversationNearBottomState(
    listState: LazyListState,
    renderedTimelineSize: Int,
    trailingRowCount: Int = 0,
    timelineViewport: ConversationTimelineViewport? = null,
): State<Boolean> =
    remember(listState, renderedTimelineSize, trailingRowCount, timelineViewport) {
        derivedStateOf {
            isNearBottom(
                listState,
                renderedTimelineSize,
                trailingRowCount,
                timelineViewport,
            )
        }
    }
