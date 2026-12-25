package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationUnreadBadge
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.advanceConversationReadAnchor
import dev.ipf.whitenoise.android.state.logUnreadBadgeTransition

/** The frozen entry unread state of [controller]'s chat, opened as [sessionIdentity] from [row]'s unread count. */
@Composable
internal fun rememberControllerEntryUnreadSnapshot(
    controller: ConversationController,
    sessionIdentity: Any,
    row: ChatListRowFfi?,
    projectionUnread: Int,
): ConversationEntryUnreadSnapshot =
    rememberConversationEntryUnreadSnapshot(
        controllerIdentity = sessionIdentity,
        projectionUnread = projectionUnread,
        projectionFirstUnreadMessageId = row?.firstUnreadMessageIdHex,
        projectionAvailable = row != null,
        // A one-row chat-list seed cannot establish the authoritative unread
        // boundary. Freeze only after MDK's first real page replaces it.
        timeline = if (controller.initialTimelineSeedActive) emptyList() else controller.timeline,
        readAnchorMessageId = row?.lastReadMessageIdHex,
        newestMessageLoaded = { !controller.hasMoreAfterTimeline },
    )

/**
 * Reconciles the read anchor and Jump to newest badge in their own composition scope.
 * [projectionUnread] comes from the live chat-list row when available. [readable] is false while a first search
 * landing keeps the transcript hidden, so the rows the list rests on meanwhile are not taken as read.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList") // The screen's unread owners and the rows they are measured over.
internal fun ConversationUnreadTracking(
    controller: ConversationController,
    renderedTimeline: List<TimelineMessage>,
    timelineViewport: ConversationTimelineViewport,
    trailingRowCount: Int,
    initialTimelineAnchored: Boolean,
    readable: () -> Boolean,
    projectionUnread: Int?,
    readAnchor: MutableState<String?>,
    badge: MutableState<ConversationUnreadBadge>,
) {
    ConversationReadAnchorEffect(
        controller = controller,
        readAnchor = readAnchor,
        renderedTimeline = renderedTimeline,
        timelineViewport = timelineViewport,
        trailingRowCount = trailingRowCount,
        initialTimelineAnchored = initialTimelineAnchored,
        readable = readable,
    )
    val readAnchorMessageId = readAnchor.value
    ConversationUnreadBadgeReconcileEffect(
        badge = badge,
        anchored = initialTimelineAnchored,
        timeline = controller.timeline,
        readAnchorMessageId = readAnchorMessageId,
        projectionUnread = projectionUnread,
        windowReachesTail = !controller.hasMoreAfterTimeline,
        onTransition = { before, after ->
            logUnreadBadgeTransition("DMConversation", before, after, controller.timeline.size)
        },
    )
}

/**
 * Advances [readAnchor] to the message id of the deepest row the user has settled on. The candidate id is a key so
 * an optimistic UUID being replaced in the same list slot still advances the anchor to the confirmed message. A
 * missing durable watermark rebases only at the fully loaded tail; while a newer page exists it may be off-window
 * and must remain monotonic.
 *
 * A row only counts once it clears the composer outright. The transcript rests with the next message showing a
 * sliver above the composer, and taking that sliver as read deducted a message from the unread badge that nobody
 * had seen. Scrolling recomposes only this effect, never the screen that owns the anchor.
 *
 * In a chat that overflows, a new message starts below the edge for a frame before the list follows it. The position
 * is therefore collected rather than read once per key change, so the row the list settles on is always the last one
 * applied. The same collection starts counting once [readable] turns true, with the row the list rests on by then.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList") // The anchor and the rows it is measured over.
private fun ConversationReadAnchorEffect(
    controller: ConversationController,
    readAnchor: MutableState<String?>,
    renderedTimeline: List<TimelineMessage>,
    timelineViewport: ConversationTimelineViewport,
    trailingRowCount: Int,
    initialTimelineAnchored: Boolean,
    readable: () -> Boolean,
) {
    val renderedSize = renderedTimeline.size
    val currentRenderedTimeline by rememberUpdatedState(renderedTimeline)
    val currentReadable by rememberUpdatedState(readable)
    val highestVisibleTimelineIndex =
        remember(timelineViewport, renderedSize, trailingRowCount) {
            derivedStateOf {
                // The reading viewport rather than the raw layout, and within it only a row that
                // clears the composer outright. Counting a row the composer covers, or one left
                // showing a sliver above it, clears an unread badge for a message nobody has read.
                val newest =
                    timelineViewport.readingLayoutInfo().newestReadRow(
                        timelineListIndices = trailingRowCount until trailingRowCount + renderedSize,
                        leadingSenderGapPx = timelineViewport.senderGapMeasurements::get,
                    )
                if (newest == null || renderedSize == 0) return@derivedStateOf -1
                // Reversed layout, bottom to top: [maybe bottom error]
                // [timeline items, newest first][maybe older-loading]
                // [maybe top error][maybe group recovery][top spacer].
                // The lowest fully clear index is therefore the newest row actually read.
                conversationTimelineIndexForListIndex(
                    listIndex = newest.index,
                    timelineSize = renderedSize,
                    trailingRowCount = trailingRowCount,
                ).coerceIn(0, renderedSize - 1)
            }
        }
    val currentHighestVisibleMessageId =
        renderedTimeline
            .getOrNull(highestVisibleTimelineIndex.value)
            ?.record
            ?.messageIdHex
    LaunchedEffect(
        controller,
        initialTimelineAnchored,
        highestVisibleTimelineIndex,
        currentHighestVisibleMessageId,
        controller.lastReadMessageId,
    ) {
        snapshotFlow { if (currentReadable()) highestVisibleTimelineIndex.value else -1 }.collect { visibleIndex ->
            val timeline = currentRenderedTimeline
            val idx =
                conversationReadAnchorCandidateIndex(
                    initialTimelineAnchored = initialTimelineAnchored,
                    highestVisibleTimelineIndex = visibleIndex,
                )
            if (idx < 0) return@collect
            readAnchor.value =
                advanceConversationReadAnchor(
                    timeline = timeline,
                    currentUiAnchorId = readAnchor.value,
                    durableAnchorId = controller.lastReadMessageId,
                    candidateIndex = idx,
                    canRebaseMissingAnchor =
                        idx == timeline.lastIndex &&
                            !controller.hasMoreAfterTimeline,
                )
        }
    }
}
