package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChangedIgnoreConsumed
import kotlinx.coroutines.delay

private class ChatListRowMotionHistory {
    var orderedRowIds: List<String>? = null
    var placementDurationMillis: Int = CHAT_LIST_ROW_PLACEMENT_MILLIS
}

/**
 * Keeps adjacent reorders quick while bounding the velocity of a visible row
 * promoted across several slots. Every row in one reorder receives the same
 * duration, so the promoted row and the displaced block settle together.
 * Returns zero while [resumeBaseline] is active: rows snap and no placement
 * gate closes (#3780).
 */
@Composable
internal fun rememberChatListRowPlacementDurationMillis(
    orderedRowIds: List<String>,
    pinnedBoundaryIndex: Int?,
    datasetKey: ChatListDatasetKey,
    headPromotionEligible: () -> Boolean,
    resumeBaseline: ChatListResumeBaseline = ChatListResumeBaseline.None,
): Int {
    val history =
        remember(datasetKey, pinnedBoundaryIndex) {
            ChatListRowMotionHistory()
        }
    val currentOrder = remember(orderedRowIds) { orderedRowIds.toList() }
    val previousOrder = history.orderedRowIds
    val durationMillis =
        if (previousOrder == currentOrder) {
            history.placementDurationMillis
        } else {
            chatListRowPlacementDurationMillis(
                previousOrder = previousOrder,
                currentOrder = currentOrder,
                pinnedBoundaryIndex = pinnedBoundaryIndex,
                headPromotionEligible = Snapshot.withoutReadObservation(headPromotionEligible),
            )
        }

    SideEffect {
        history.orderedRowIds = currentOrder
        history.placementDurationMillis = durationMillis
    }
    return if (resumeBaseline.active) 0 else durationMillis
}

internal fun chatListRowPlacementDurationMillis(
    previousOrder: List<String>?,
    currentOrder: List<String>,
    pinnedBoundaryIndex: Int?,
    headPromotionEligible: Boolean,
): Int {
    if (!headPromotionEligible || pinnedBoundaryIndex != null || previousOrder == null) {
        return CHAT_LIST_ROW_PLACEMENT_MILLIS
    }
    val travelSlots = chatListHeadPromotionTravelSlots(previousOrder, currentOrder) ?: 1
    val extraSlots = (travelSlots - 1).coerceAtLeast(0)
    return (
        CHAT_LIST_ROW_PLACEMENT_MILLIS +
            extraSlots * CHAT_LIST_ROW_PLACEMENT_EXTRA_MILLIS_PER_SLOT
    ).coerceAtMost(CHAT_LIST_ROW_PLACEMENT_MAX_MILLIS)
}

private fun chatListHeadPromotionTravelSlots(
    previousOrder: List<String>,
    currentOrder: List<String>,
): Int? {
    if (previousOrder.size != currentOrder.size || currentOrder.isEmpty()) return null
    val promotedId = currentOrder.first()
    val previousIndex = previousOrder.indexOf(promotedId)
    val isSinglePromotion =
        previousIndex > 0 &&
            currentOrder.indices.all { targetIndex ->
                val expectedPreviousIndex =
                    when {
                        targetIndex == 0 -> previousIndex
                        targetIndex <= previousIndex -> targetIndex - 1
                        else -> targetIndex
                    }
                currentOrder[targetIndex] == previousOrder[expectedPreviousIndex]
            }
    return previousIndex.takeIf { isSinglePromotion }
}

private const val CHAT_LIST_ROW_PLACEMENT_EXTRA_MILLIS_PER_SLOT = 30
internal const val CHAT_LIST_ROW_PLACEMENT_MAX_MILLIS = 360

/**
 * Keyed placement and membership fade. A zero duration removes the item animation: rows,
 * including inserted ones, appear fully drawn in their new slots, and placement still running
 * from before the snap is dropped. [rememberChatListResumeBaseline] recomposes once after the
 * snap so live motion starts again from the snapped slots.
 */
internal fun LazyItemScope.chatListPlacementMotion(placementDurationMillis: Int): Modifier =
    Modifier.animateItem(
        fadeInSpec = if (placementDurationMillis > 0) tween(CHAT_LIST_MEMBERSHIP_FADE_MILLIS) else null,
        placementSpec = if (placementDurationMillis > 0) tween(placementDurationMillis) else null,
        fadeOutSpec = null,
    )

private data class ChatListPlacementRows(
    val ids: List<String>,
    val pinnedBoundaryIndex: Int?,
    val leadingItemCount: Int,
) {
    /** Returns movement ranges when each is outside the measured viewport and its adjacent slots. */
    @Suppress("ReturnCount") // Independent guards keep uncertain or unmeasured layouts on the full input gate.
    fun changedSlotsOutsideViewport(
        previous: ChatListPlacementRows,
        listState: LazyListState,
    ): List<IntRange>? {
        if (ids.size != previous.ids.size || pinnedBoundaryIndex != previous.pinnedBoundaryIndex) return null
        if (leadingItemCount != 0 || previous.leadingItemCount != 0 || listState.isScrollInProgress) return null
        val boundary = pinnedBoundaryIndex?.takeIf { it in ids.indices }
        val layout = listState.layoutInfo
        val expectedItems = ids.size + if (boundary == null) 0 else 1
        if (layout.totalItemsCount != expectedItems) return null
        if (layout.visibleItemsInfo.any { item -> item.key != previous.keyAtSlot(item.index, boundary) }) return null

        val moves = rowTravelFrom(previous, boundary) ?: return null
        if (moves.isEmpty() || moves.any(layout::overlapsPlacement)) return null
        return moves.mergePlacementRanges()
    }

    /** Tracks each moved key across its old and new slots when row membership is unchanged. */
    private fun rowTravelFrom(
        previous: ChatListPlacementRows,
        boundary: Int?,
    ): List<IntRange>? {
        /** Translate data-row indices past the pinned section separator. */
        fun slot(row: Int) = row + if (boundary != null && row >= boundary) 1 else 0

        val previousIndices = previous.ids.withIndex().associateTo(mutableMapOf()) { (index, id) -> id to index }
        return ids.mapIndexedNotNull { index, id ->
            val oldIndex = previousIndices.remove(id) ?: return null
            if (oldIndex == index) null else slot(minOf(oldIndex, index))..slot(maxOf(oldIndex, index))
        }
    }

    /** The key a measured slot must still have in the previously published order. */
    private fun keyAtSlot(
        slot: Int,
        boundary: Int?,
    ): Any? =
        when {
            slot == boundary -> CHAT_LIST_PINNED_BOUNDARY_KEY
            boundary != null && slot > boundary -> ids.getOrNull(slot - 1)
            else -> ids.getOrNull(slot)
        }
}

/** Keeps one adjacent slot guarded as the viewport approaches moving rows. */
private fun LazyListLayoutInfo.overlapsPlacement(changedSlots: IntRange): Boolean {
    val first = visibleItemsInfo.firstOrNull()?.index ?: return true
    val last = visibleItemsInfo.last().index
    return last + 1 >= changedSlots.first && first - 1 <= changedSlots.last
}

/** Merges overlapping row travel without blocking stationary slots between separate movements. */
private fun List<IntRange>.mergePlacementRanges(): List<IntRange> {
    val merged = mutableListOf<IntRange>()
    for (range in sortedBy(IntRange::first)) {
        val previous = merged.lastOrNull()
        if (previous != null && previous.last >= range.first) {
            merged[merged.lastIndex] = previous.first..maxOf(previous.last, range.last)
        } else {
            merged.add(range)
        }
    }
    return merged
}

/** What one account's list has shown so far, committed with each composition. */
private class ChatListPlacementGateHistory {
    var previous: ChatListPlacementGate? = null
        private set
    private var datasetKey: ChatListDatasetKey? = null
    private var rowsShown = false

    /**
     * True when [rows] are the first this account shows and they fill a list that was already
     * empty. No earlier row could be under the finger, so nothing can move out from beneath a tap.
     * A change of folder, archive or query in the same composition keeps its guard.
     */
    fun isFirstPopulation(
        rows: ChatListPlacementRows,
        datasetKey: ChatListDatasetKey,
    ): Boolean = previous != null && !rowsShown && rows.ids.isNotEmpty() && datasetKey == this.datasetKey

    /** Search results are rows on screen too, although their ids are not part of [gate]. */
    fun commit(
        gate: ChatListPlacementGate,
        datasetKey: ChatListDatasetKey,
        searchActive: Boolean,
    ) {
        previous = gate
        this.datasetKey = datasetKey
        rowsShown = rowsShown || searchActive || gate.rows.ids.isNotEmpty()
    }
}

private class ChatListPlacementGate(
    val rows: ChatListPlacementRows,
    val resumeEpoch: Int,
    val offscreenChanges: List<IntRange>?,
    val firstPopulation: Boolean,
    initiallyPending: Boolean,
) {
    var pending by mutableStateOf(initiallyPending)
}

/**
 * Placement state shared by the row and head input guards. [firstPopulation] marks rows that
 * filled an empty list, which neither guard treats as movement (#5901).
 */
internal data class ChatListRowPlacementStatus(
    val inProgress: Boolean,
    val startedOutsideViewport: Boolean,
    val firstPopulation: Boolean,
)

/**
 * Closes row actions while a placement transition can move a visible row (#1828).
 * An unchanged measured range leaves input open until the viewport approaches
 * the moving rows. Shape changes and unverified layouts keep the full guard.
 * A zero duration places rows without motion, so input stays open.
 * The first layout for a different account or runtime has no previous rows to move,
 * and neither do the first rows to fill that account's empty list (#5901).
 * Keep gating changes of folder, search or archive within the same account.
 * [orderedRowIds] is empty while [searchActive], when search results are on screen instead.
 * A new [resumeEpoch] replaces a gate closed before the app was hidden (#3780).
 */
@Composable
internal fun rememberChatListRowPlacementGate(
    orderedRowIds: List<String>,
    pinnedBoundaryIndex: Int?,
    leadingItemCount: Int,
    datasetKey: ChatListDatasetKey,
    searchActive: Boolean,
    placementDurationMillis: Int = CHAT_LIST_ROW_PLACEMENT_MILLIS,
    resumeEpoch: Int = 0,
    listState: LazyListState? = null,
): ChatListRowPlacementStatus {
    val history = remember(datasetKey.accountRef, datasetKey.runtimeGeneration) { ChatListPlacementGateHistory() }
    val rows =
        remember(orderedRowIds, pinnedBoundaryIndex, leadingItemCount) {
            ChatListPlacementRows(orderedRowIds, pinnedBoundaryIndex, leadingItemCount)
        }
    val gate =
        remember(history, rows, resumeEpoch) {
            val previous = history.previous
            val firstPopulation = history.isFirstPopulation(rows, datasetKey)
            val offscreenChanges =
                Snapshot.withoutReadObservation {
                    if (previous == null || listState == null) return@withoutReadObservation null
                    val changed =
                        rows.changedSlotsOutsideViewport(previous.rows, listState) ?: return@withoutReadObservation null
                    if (previous.resumeEpoch == resumeEpoch && previous.pending) {
                        previous.offscreenChanges?.let { (it + changed).mergePlacementRanges() }
                    } else {
                        changed
                    }
                }
            ChatListPlacementGate(
                rows,
                resumeEpoch,
                offscreenChanges,
                firstPopulation,
                initiallyPending =
                    previous != null && !firstPopulation && rows.ids.isNotEmpty() && placementDurationMillis > 0,
            )
        }
    SideEffect { history.commit(gate, datasetKey, searchActive) }
    LaunchedEffect(gate) {
        if (!gate.pending) return@LaunchedEffect
        delay(placementDurationMillis.toLong())
        gate.pending = false
    }
    val inProgress =
        remember(gate, listState) {
            derivedStateOf(structuralEqualityPolicy()) {
                if (!gate.pending) return@derivedStateOf false
                val offscreenChanges = gate.offscreenChanges ?: return@derivedStateOf true
                val layout = listState?.layoutInfo ?: return@derivedStateOf true
                offscreenChanges.any(layout::overlapsPlacement)
            }
        }.value
    return ChatListRowPlacementStatus(inProgress, gate.offscreenChanges != null, gate.firstPopulation)
}

/**
 * Stops a press from activating a row if the chat-list input gate is closed at
 * any point during that press. The generation survives a close/reopen between
 * two pointer events, so releasing an old press after placement settles cannot
 * activate a row at its new location.
 *
 * Movements are never blocked. Only the press and its release are consumed, and
 * the release stays available once the list or a row swipe below has consumed a
 * movement of that pointer: the row press is already cancelled then, and the
 * list needs the release to start its fling. ChatSwipeActions itself refuses the
 * swipes of a press that lived through a closure. Row long presses close with the
 * row's own flag.
 *
 * This is one detector on the list container (not one per row). In the steady
 * state it only compares a generation and notes which pointers scroll or swipe.
 */
@Composable
internal fun Modifier.cancelPointersAcrossChatListMotion(interactionsEnabled: Boolean): Modifier {
    val gateState = remember { ChatListPointerGateState(interactionsEnabled) }
    SideEffect { gateState.update(interactionsEnabled) }
    return pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val startedGeneration = gateState.closureGeneration
            var cancelled = !gateState.interactionsEnabled
            if (cancelled) down.consume()
            val scrollingPointers = mutableSetOf<PointerId>()
            var pointerPressed = true
            while (pointerPressed) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                cancelled =
                    cancelled ||
                    !gateState.interactionsEnabled ||
                    gateState.closureGeneration != startedGeneration
                if (cancelled) event.changes.forEach { it.consumePress(scrolling = it.id in scrollingPointers) }
                pointerPressed = event.changes.any { it.pressed }
                // The list and its rows have handled the event by the time this container's Main pass runs.
                awaitPointerEvent(PointerEventPass.Main).changes.forEach { change ->
                    if (change.isConsumed && change.positionChangedIgnoreConsumed()) scrollingPointers += change.id
                }
            }
        }
    }
}

/** Consumes a press and, unless its pointer already scrolls the list or swipes a row, the release that would click. */
private fun PointerInputChange.consumePress(scrolling: Boolean) {
    if (changedToDownIgnoreConsumed() || (changedToUpIgnoreConsumed() && !scrolling)) consume()
}

private class ChatListPointerGateState(
    var interactionsEnabled: Boolean,
) {
    var closureGeneration: Long = 0L
        private set

    fun update(enabled: Boolean) {
        if (interactionsEnabled && !enabled) closureGeneration += 1L
        interactionsEnabled = enabled
    }
}
