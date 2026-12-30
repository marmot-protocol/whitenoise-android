package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Rows the app keeps beyond MDK's bounded window.
 *
 * MDK retains at most 200 rows and trims the far end as its window slides, so before this the app
 * dropped whatever the window dropped: three older pages evicted the newest rows, a jump back to
 * them needed a whole-list swap, and a new arrival while reading rebuilt the transcript. The app
 * now keeps every row it has shown as long as the window stays contiguous with them, up to
 * [MAX_RETAINED_TIMELINE_ROWS], evicts from whichever end is farthest from the rows the latest
 * window covers, and drops only the rows a window proves gone (see [departedRetainedIds]).
 */
internal const val MAX_RETAINED_TIMELINE_ROWS = 600

/**
 * Where a replaced window's ordinals start. An extended window aligns its rows to the ordinal of a
 * row both hold, which for an older page means counting down from it; starting a replacement this
 * high keeps that subtraction inside the unsigned range for any conversation a reader can page.
 */
internal const val AUTHORITATIVE_ORDER_BASE: ULong = 4_294_967_296uL // 2^32

/**
 * Returns an immutable structurally shared snapshot of [ConversationController.timelineRecords]
 * and [ConversationController.authoritativeTimelineOrderByMessageId] in O(1) when the cached
 * snapshot matches [ConversationController.timelineIndexRevision].
 */
internal fun ConversationController.currentImmutableIndexSnapshot(): ImmutableWindowIndexSnapshot {
    val currentRevision = timelineIndexRevision.value
    val cached = cachedWindowIndexSnapshot
    if (cached != null && cached.revision == currentRevision) {
        return cached
    }
    val fresh =
        ImmutableWindowIndexSnapshot(
            revision = currentRevision,
            recordsById = PersistentOverlayMap.copyOf(timelineRecords),
            orderById = PersistentOverlayMap.copyOf(authoritativeTimelineOrderByMessageId),
        )
    cachedWindowIndexSnapshot = fresh
    return fresh
}

/** Returns an immutable map of currently shown records for off-main reads in O(1) when cached. */
internal fun ConversationController.currentImmutableShownRecords(): Map<String, TimelineMessageRecordFfi> =
    currentImmutableIndexSnapshot()
        .recordsById

/** Advances [ConversationController.cachedWindowIndexSnapshot] in O(delta) after an additive commit. */
internal fun ConversationController.advanceCachedIndexSnapshot(
    baseSnapshot: ImmutableWindowIndexSnapshot?,
    updatedRecords: Map<String, TimelineMessageRecordFfi>,
    updatedOrder: Map<String, ULong>,
) {
    if (baseSnapshot == null) {
        cachedWindowIndexSnapshot = null
        return
    }
    val next =
        baseSnapshot.withUpdates(
            nextRevision = timelineIndexRevision.value,
            updatedRecords = updatedRecords,
            updatedOrder = updatedOrder,
        )
    cachedWindowIndexSnapshot =
        next.takeIf {
            it.recordsById.size == timelineRecords.size &&
                it.orderById.size == authoritativeTimelineOrderByMessageId.size
        }
}

/** Captures immutable record, bridge and ordinal indexes before suspending on the preparation dispatcher. */
internal fun ConversationController.currentWindowApplySnapshot(): WindowApplySnapshot {
    val indexSnapshot = currentImmutableIndexSnapshot()
    return WindowApplySnapshot(
        heldRecords = emptyList(),
        pendingProjectionIds =
            if (pendingProjectionsAwaitingBridge.isEmpty()) {
                emptySet()
            } else {
                pendingProjectionsAwaitingBridge.keys.toSet()
            },
        heldOrder = indexSnapshot.orderById,
        unprojectedRecordIds =
            if (timelineItemsById.unprojectedRecordIds.isEmpty()) {
                emptySet()
            } else {
                timelineItemsById.unprojectedRecordIds.toSet()
            },
        indexMutationRevision = indexSnapshot.revision,
        heldRecordsById = indexSnapshot.recordsById,
        indexSnapshot = indexSnapshot,
    )
}

/**
 * Installs the prepared ordinals: a replacement starts from nothing, an extension merges the page's
 * aligned ordinals over the ones retained rows already carry. On a clean extension, only rows whose
 * ordinal actually changed are written.
 */
internal fun ConversationController.installAuthoritativeOrder(
    prepared: PreparedWindowApply,
    fastExtend: Boolean = false,
) {
    if (prepared.mode == WindowApplyMode.REPLACE) {
        authoritativeTimelineOrderByMessageId.clear()
        authoritativeTimelineOrderByMessageId.putAll(prepared.authoritativeOrder)
    } else if (fastExtend) {
        if (prepared.changedAuthoritativeOrder.isNotEmpty()) {
            authoritativeTimelineOrderByMessageId.putAll(prepared.changedAuthoritativeOrder)
        }
    } else {
        authoritativeTimelineOrderByMessageId.putAll(prepared.authoritativeOrder)
    }
}

/**
 * Keeps the retained timeline under [MAX_RETAINED_TIMELINE_ROWS] by dropping the rows farthest from
 * the window just applied, oldest-end and newest-end alike, so what the reader is looking at and
 * what MDK is following both survive. Rows without an ordinal, pending-bridge rows and optimistic
 * rows are never candidates.
 */
internal fun ConversationController.pruneRetainedTimelineRows(prepared: PreparedWindowApply): List<String> {
    val excess = timelineRecords.size - MAX_RETAINED_TIMELINE_ROWS
    if (excess <= 0 || prepared.authoritativeOrder.isEmpty()) return emptyList()
    val windowLow = prepared.authoritativeOrder.values.min()
    val windowHigh = prepared.authoritativeOrder.values.max()
    val protected = prepared.authoritativeOrder.keys + pendingProjectionsAwaitingBridge.keys
    val evicted =
        timelineRecords.keys
            .asSequence()
            .filter { it !in protected }
            .mapNotNull { id ->
                authoritativeTimelineOrderByMessageId[id]?.let { id to distanceOutside(it, windowLow, windowHigh) }
            }.filter { (_, distance) -> distance > 0uL }
            .sortedByDescending { (_, distance) -> distance }
            .take(excess)
            .map { (id, _) -> id }
            .toList()
    if (evicted.any { authoritativeTimelineOrderByMessageId.getValue(it) < windowLow }) {
        window.pagePosition.onOldestRowsEvicted()
    }
    evicted.forEach(::removeProjectedRecord)
    return evicted
}

/**
 * Held rows an extending page proves gone: any held row beyond an edge the page marks final, since
 * MDK's window is contiguous and nothing can lie past a final edge. Rows beyond an edge with more
 * history behind it were merely slid past and stay retained, as does a row the exact send bridge
 * still owns ([pendingProjectionIds]), whatever the page says. A held row ordered inside the span of
 * [pageOrder] that the page no longer carries would also be gone, but a removal inside the span
 * moves the rows after it, so `windowOrderShift` already turns such a page into a replacement; the
 * interior branch here only guarantees an EXTEND never keeps a row inside its span that the page lacks.
 */
internal fun departedRetainedIds(
    page: TimelinePageFfi,
    heldOrder: Map<String, ULong>,
    pageOrder: Map<String, ULong>,
    pendingProjectionIds: Set<String> = emptySet(),
): Set<String> {
    if (pageOrder.isEmpty()) return emptySet()
    val low = pageOrder.values.min()
    val high = pageOrder.values.max()
    val pageIds = page.messages.mapTo(HashSet(page.messages.size)) { it.messageIdHex }
    return heldOrder
        .filter { (id, ordinal) ->
            id !in pageIds &&
                id !in pendingProjectionIds &&
                when {
                    ordinal < low -> !page.hasMoreBefore
                    ordinal > high -> !page.hasMoreAfter
                    else -> true
                }
        }.keys
}

/** Whether rows held from before an extending page stay, which they do unless the page starts the history. */
internal fun keepsRowsBefore(
    page: TimelinePageFfi,
    heldOrder: Map<String, ULong>,
    pageOrder: Map<String, ULong>,
): Boolean {
    val low = pageOrder.values.minOrNull() ?: return false
    return page.hasMoreBefore && heldOrder.values.any { it < low }
}

/**
 * The oldest retained authoritative row when [handle]'s window does not reach it. MDK starts again from the opening
 * size when a window returns to the newest message, while the timeline keeps the rows it has shown. Reading from
 * [ConversationController.authoritativeTimelineOrderByMessageId] stays aligned with [keepsRowsBefore],
 * [pruneRetainedTimelineRows], and `progressPageLoad`, even when locally hidden or expired rows sit at the older edge.
 * Rows in [goneIds] are passed over.
 */
internal fun ConversationController.oldestShownRowOutsideWindow(
    handle: PagingHandle,
    goneIds: Set<String> = emptySet(),
): String? {
    val windowRows = handle.latestInstalledPage?.messages ?: return null
    val oldestRetained =
        authoritativeTimelineOrderByMessageId.entries
            .asSequence()
            .filter { (id, _) -> id !in goneIds && retainsTimelineRecord(id) }
            .minByOrNull { (_, ordinal) -> ordinal }
            ?.key
    return oldestRetained?.takeIf { id -> windowRows.none { it.messageIdHex == id } }
}

/**
 * Moves the window to the oldest retained row; callers hold the active-call guard. Null when it reaches that row
 * already or cannot jump, or once [handle] has retired. Rows MDK dropped while its window was elsewhere stay until
 * the search is over, because live windows are published meanwhile. They then go in one step, without the 200-row
 * trimming of live changes, and are named to the screen, which drops a selected one.
 */
internal suspend fun ConversationController.moveToOldestShownRow(handle: PagingHandle): TimelinePageOutcome? {
    val goneIds = linkedSetOf<String>()
    var outcome: TimelinePageOutcome? = null
    var target = if (ownsTimelineHandle(handle)) oldestShownRowOutsideWindow(handle) else null
    try {
        while (target != null && ownsTimelineHandle(handle)) {
            val currentTarget = target
            val jump = withContext(Dispatchers.IO) { handle.jumpToMessage(currentTarget) }
            target =
                when {
                    jump is ConversationJumpOutcome.Window -> {
                        outcome = jump.outcome
                        null
                    }
                    jump == ConversationJumpOutcome.Missing && ownsTimelineHandle(handle) -> {
                        goneIds += currentTarget
                        oldestShownRowOutsideWindow(handle, goneIds)
                    }
                    else -> null
                }
        }
    } finally {
        if (goneIds.isNotEmpty() && ownsTimelineHandle(handle)) {
            // A window still being prepared stays valid so its new rows still land, but it must drop the rows just
            // confirmed missing instead of reinserting them or retiring their removal notice.
            window.pagePosition.noteMissingRows(timelineWindowGeneration.capture(), goneIds)
            pendingTimelineRemovedMessageIds = pendingTimelineRemovedMessageIds + goneIds
            goneIds.forEach { id ->
                removeProjectedRecord(id)
                messageById.remove(id)
                optimisticMessages.remove("msg:$id")
            }
            cachedWindowIndexSnapshot = null
            protectedTimelineMessageIds.removeAll(goneIds)
            pruneConfirmedOptimisticMessages()
            reactionState.pruneConfirmedOptimisticReactions()
            reactionState.recomputeReactions(goneIds)
            messageById.retainTimelineWindow()
            optimisticEdits.retainTimelineWindow()
            pruneMessageOverlaysToWindow()
            publishTimelineFromIndexes()
        }
    }
    return outcome
}

/** How far [order] lies outside the closed range, zero when inside it. */
private fun distanceOutside(
    order: ULong,
    low: ULong,
    high: ULong,
): ULong =
    when {
        order < low -> low - order
        order > high -> order - high
        else -> 0uL
    }
