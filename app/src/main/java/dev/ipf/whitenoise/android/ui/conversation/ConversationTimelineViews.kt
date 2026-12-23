package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.cachedHiddenMessageIdsInGroup
import dev.ipf.whitenoise.android.state.timelineMayContainHiddenRows
import dev.ipf.whitenoise.android.state.timelineMayHaveRetentionExpiries

/**
 * Returns the transcript-visible rows of [timeline], reusing [timeline] directly in O(1) when the
 * controller's index proves no edit or agent rows are present and there are no pending device-only hides.
 */
internal fun visibleConversationTimeline(
    timeline: List<TimelineMessage>,
    mayContainHiddenRows: Boolean,
    pendingLocalHideIds: Set<String> = emptySet(),
): List<TimelineMessage> =
    when {
        pendingLocalHideIds.isNotEmpty() ->
            timeline.filter { row ->
                row.record.messageIdHex !in pendingLocalHideIds &&
                    (!mayContainHiddenRows || conversationTimelineRowVisible(row))
            }
        mayContainHiddenRows -> timeline.filter(::conversationTimelineRowVisible)
        else -> timeline
    }

/** Keeps an accepted local hide masked until this controller publishes the filtered transcript. */
internal fun ConversationController.unpublishedLocalHideIds(): Set<String> {
    val pending = batchDeletePresentation.pendingLocalHideIds.value
    val cached = appState.cachedHiddenMessageIdsInGroup(conversationAccountRef, group.groupIdHex)
    val applied = publishedTimelineScanFlags.appliedLocalHideIds
    return if (cached === applied || cached.isEmpty()) pending else pending + (cached - applied)
}

/** Reads the same live rows used for drawing the transcript, including unpublished local hides. */
internal fun ConversationController.visibleConversationTimeline(): List<TimelineMessage> =
    visibleConversationTimeline(
        timeline = timeline,
        mayContainHiddenRows = timelineMayContainHiddenRows,
        pendingLocalHideIds = unpublishedLocalHideIds(),
    )

/** Checks a single row against the transcript filter without materializing the visible list. */
internal fun ConversationController.isVisibleConversationRow(row: TimelineMessage): Boolean =
    row.record.messageIdHex !in unpublishedLocalHideIds() && conversationTimelineRowVisible(row)

/**
 * Returns detached `(presentationId, messageIdHex)` anchor keys without retaining [TimelineMessage]
 * bodies. Reuses [controller]'s structurally shared [ConversationController.publishedTimelineAnchorKeys]
 * in O(1) when no rows were filtered out.
 */
internal fun timelineAnchorKeys(
    rows: List<TimelineMessage>,
    controller: ConversationController,
): List<Pair<String, String>> =
    timelineAnchorKeys(
        rows = rows,
        publishedAnchorKeys = controller.publishedTimelineAnchorKeys,
        mayContainHiddenRows = controller.timelineMayContainHiddenRows || rows !== controller.timeline,
    )

/**
 * Returns detached `(presentationId, messageIdHex)` anchor keys without retaining [TimelineMessage]
 * bodies. Reuses [publishedAnchorKeys] in O(1) when no rows were filtered out.
 */
internal fun timelineAnchorKeys(
    rows: List<TimelineMessage>,
    publishedAnchorKeys: List<Pair<String, String>>,
    mayContainHiddenRows: Boolean,
): List<Pair<String, String>> =
    if (!mayContainHiddenRows && publishedAnchorKeys.size == rows.size) {
        publishedAnchorKeys
    } else if (rows.isEmpty()) {
        emptyList()
    } else {
        rows.map { it.presentationId to it.record.messageIdHex }
    }

/** Remembers the newest-first presentation-id scroll-indicator view derived from [anchorKeys]. */
@Composable
internal fun rememberTimelineScrollIndicatorKeys(anchorKeys: List<Pair<String, String>>): List<String> =
    remember(anchorKeys) { reversedPresentationKeysFromAnchors(anchorKeys) }

/**
 * Zero-copy newest-first [List] view of presentation ids derived from detached [anchorKeys],
 * holding no reference to [TimelineMessage] bodies.
 */
internal fun reversedPresentationKeysFromAnchors(anchorKeys: List<Pair<String, String>>): List<String> =
    if (anchorKeys.isEmpty()) {
        emptyList()
    } else {
        object : AbstractList<String>(), RandomAccess {
            override val size: Int get() = anchorKeys.size

            /** Returns the newest-first presentation id at [index]. */
            override fun get(index: Int): String = anchorKeys[anchorKeys.size - 1 - index].first
        }
    }

/** Returns positive retention expiry timestamps in [rows], or empty in O(1) when no row carries a deadline. */
internal fun timelineRetentionExpiries(
    rows: List<TimelineMessage>,
    mayHaveExpiries: Boolean,
): List<ULong> =
    if (!mayHaveExpiries) {
        emptyList()
    } else {
        rows.mapNotNull { it.record.retentionExpiresAt?.takeIf { expiry -> expiry > 0uL } }
    }

/** Returns positive retention expiries for this controller's timeline, skipping the scan when none exist. */
internal fun ConversationController.timelineRetentionExpiries(): List<ULong> =
    timelineRetentionExpiries(
        rows = timeline,
        mayHaveExpiries = timelineMayHaveRetentionExpiries,
    )

/** Retires the frozen entry unread marker once this device sends past it, staying idle when no marker is active. */
@Composable
internal fun EntryUnreadDividerRetirementEffect(
    controller: ConversationController,
    firstUnreadMessageId: String?,
    retiredState: MutableState<Boolean>,
) {
    val boundaryTimeline = controller.timeline.takeIf { firstUnreadMessageId != null && !retiredState.value }
    LaunchedEffect(controller, firstUnreadMessageId, boundaryTimeline) {
        val activeTimeline = boundaryTimeline ?: return@LaunchedEffect
        if (hasSentMessageAfterUnreadBoundary(activeTimeline, firstUnreadMessageId)) {
            retiredState.value = true
        }
    }
}
