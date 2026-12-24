package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import dev.ipf.whitenoise.android.state.tracedPagingSection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keyed chat-row motion for head reorders and folder membership changes.
 *
 * The target list order is also the paint order: rows moving toward an earlier
 * slot stay above later rows while paths cross. Short membership fades keep
 * inserted rows from flashing through shared rows. Removed rows do not fade:
 * keeping an exiting item composed would also keep its stale pointer and
 * semantics nodes alive while another row moves into that slot (#1828).
 */
internal fun LazyItemScope.chatListRowMotion(
    targetIndex: Int,
    placementDurationMillis: Int = CHAT_LIST_ROW_PLACEMENT_MILLIS,
): Modifier = chatListPlacementMotion(placementDurationMillis).zIndex(chatListTargetZIndex(targetIndex))

internal fun chatListTargetZIndex(targetIndex: Int): Float = -targetIndex.toFloat()

internal fun chatListAutoScrollSessionStarts(
    autoScrollWasActive: Boolean,
    scrollDelta: Float,
): Boolean = !autoScrollWasActive && scrollDelta != 0f

internal fun chatListHeadDemotionTargetIndex(
    rowIndex: Int,
    pinnedBoundaryIndex: Int?,
    leadingItemCount: Int,
): Int? =
    rowIndex
        .takeIf { it >= 0 }
        ?.let { index ->
            val boundaryItems = if (pinnedBoundaryIndex != null && index >= pinnedBoundaryIndex) 1 else 0
            leadingItemCount + index + boundaryItems
        }

internal data class ChatListDatasetKey(
    val showArchived: Boolean,
    val folderId: String?,
    val query: String,
    val accountRef: String? = null,
    val runtimeGeneration: Int = 0,
    val searchFilters: GlobalSearchViewportFilters? = null,
)

/** Stable domain-row and scroll coordinates captured from the current lazy-list viewport. */
internal data class ChatListViewportAnchor(
    val chatId: String,
    val scrollOffset: Int,
    val itemIndex: Int,
    val firstVisibleItemIndex: Int,
    val firstVisibleItemScrollOffset: Int,
)

/** One user-requested departure of a pinned visible head. */
internal data class ChatListHeadDemotion(
    val chatId: String,
    val transactionId: Long,
    val viewportAnchor: ChatListViewportAnchor? = null,
    val viewportGeneration: Long = 0L,
)

private data class ChatListHeadMotionState(
    val activeHeadId: String?,
    val pinnedOrder: List<String>,
    val userGestureGeneration: Long,
    val resumeBaseline: Boolean,
    val resumeEpoch: Int,
)

private data class ChatListHeadScrollSnapshot(
    val headId: String?,
    val pinnedOrder: List<String>,
    val firstVisibleItemIndex: Int,
    val isScrollInProgress: Boolean,
    val correctionOwnsViewport: Boolean,
    val resumeBaseline: Boolean,
    val resumeEpoch: Int,
)

internal fun LazyListState.chatListViewportAnchor(visibleChatIds: Set<String>): ChatListViewportAnchor? =
    if (isScrollInProgress) {
        null
    } else {
        val layout = layoutInfo
        layout.visibleItemsInfo
            .firstOrNull { visible -> (visible.key as? String) in visibleChatIds }
            ?.let { item ->
                ChatListViewportAnchor(
                    chatId = item.key as String,
                    // Positive scroll offsets place the item above the viewport start;
                    // negative offsets preserve a row below a visible synthetic item.
                    scrollOffset = layout.viewportStartOffset - item.offset,
                    itemIndex = item.index,
                    firstVisibleItemIndex = this.firstVisibleItemIndex,
                    firstVisibleItemScrollOffset = this.firstVisibleItemScrollOffset,
                )
            }
    }

/** Retains drag generation as state so the calling screen can defer reads to motion owners. */
@Composable
internal fun rememberChatListUserGestureGeneration(listState: LazyListState): LongState {
    val generation = remember(listState) { mutableLongStateOf(0L) }
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) generation.longValue += 1L
        }
    }
    return generation
}

@Composable
private fun chatListViewportAnchorEffect(
    listState: LazyListState,
    datasetKey: ChatListDatasetKey,
    userHeadDemotion: ChatListHeadDemotion?,
    userHeadDemotionSettled: Boolean,
    userHeadDemotionTargetIndex: Int?,
    viewportGeneration: () -> Long,
    onConsumed: (ChatListHeadDemotion) -> Unit,
) {
    var consumedTransactionId by
        remember(listState, datasetKey) { mutableStateOf<Long?>(null) }
    val liveConsumedCallback by rememberUpdatedState(onConsumed)
    SideEffect {
        val demotion = userHeadDemotion?.takeIf { userHeadDemotionSettled }
        if (demotion != null && consumedTransactionId != demotion.transactionId) {
            val anchor = demotion.viewportAnchor
            val viewportAuthorityIsCurrent =
                anchor != null &&
                    demotion.viewportGeneration == viewportGeneration() &&
                    !listState.isScrollInProgress
            if (viewportAuthorityIsCurrent) {
                val demotedRowWasViewportAnchor = anchor.chatId == demotion.chatId
                val restoreIndex =
                    if (demotedRowWasViewportAnchor) {
                        anchor.firstVisibleItemIndex
                    } else {
                        userHeadDemotionTargetIndex
                    }
                val restoreOffset =
                    if (
                        demotedRowWasViewportAnchor ||
                        anchor.itemIndex == anchor.firstVisibleItemIndex
                    ) {
                        // Placement animation can temporarily change the
                        // measured item offset. Prefer LazyListState's stable
                        // scroll coordinate whenever this is the first item.
                        anchor.firstVisibleItemScrollOffset
                    } else {
                        anchor.scrollOffset
                    }
                // Key-anchoring the row that is leaving the pinned head keeps
                // that row motionless and hides its placement transition. Keep
                // the viewport coordinate for that one case so the keyed row
                // can visibly move into its unpinned slot. A different domain
                // anchor still retains its exact key and pixel offset.
                restoreIndex?.let { targetIndex ->
                    listState.requestScrollToItem(
                        index = targetIndex,
                        scrollOffset = restoreOffset,
                    )
                }
            }
            consumedTransactionId = demotion.transactionId
            liveConsumedCallback(demotion)
        }
    }
}

/** Retargets only the top viewport still owned by this promotion, respecting pinned and gesture boundaries. */
private fun shouldCorrectHeadScroll(
    previous: ChatListHeadScrollSnapshot?,
    current: ChatListHeadScrollSnapshot,
    isActiveList: Boolean,
): Boolean =
    previous != null &&
        previous.pinnedOrder == current.pinnedOrder &&
        shouldSnapChatListForHeadReorder(
            previousHeadId = previous.headId,
            currentHeadId = current.headId,
            preReorderFirstVisibleItemIndex =
                if (current.correctionOwnsViewport) 0 else previous.firstVisibleItemIndex,
            isScrollInProgress = previous.isScrollInProgress || current.isScrollInProgress,
            isActiveList = isActiveList,
        )

/**
 * Closes row input in the first composition that publishes a new active head
 * unless [rowPlacement] proves the change started outside the viewport or only
 * filled an empty list, which has no earlier head to move (#5901).
 *
 * [ChatListActiveHeadScrollEffect] cannot provide that first-frame guarantee:
 * effects start only after composition, when keyed rows may already be moving.
 * A dataset replacement establishes a fresh baseline instead of treating its
 * first head as a live promotion. Re-keying by [activeHeadId] creates a fresh
 * gate even when rapid activity returns to an earlier head before settling.
 * The placement guard still protects readers scrolling into moving rows,
 * and an actual scroll correction always keeps its own guard.
 * While [resumeBaseline] is active nothing moves under the user's finger, so
 * the gate stays open, and each return from the background starts fresh (#3780).
 */
@Composable
internal fun rememberChatListHeadReorderGate(
    activeHeadId: String?,
    datasetKey: ChatListDatasetKey,
    isActiveList: Boolean,
    scrollCorrectionInProgress: Boolean,
    rowPlacement: ChatListRowPlacementStatus,
    resumeBaseline: ChatListResumeBaseline = ChatListResumeBaseline.None,
): Boolean {
    var datasetCompositionEstablished by
        remember(datasetKey, isActiveList) { mutableStateOf(false) }
    var synchronousGateInProgress by
        remember(datasetKey, isActiveList, activeHeadId, resumeBaseline.epoch) {
            mutableStateOf(
                datasetCompositionEstablished &&
                    isActiveList &&
                    activeHeadId != null &&
                    !rowPlacement.startedOutsideViewport &&
                    !rowPlacement.firstPopulation &&
                    !resumeBaseline.active,
            )
        }

    SideEffect { datasetCompositionEstablished = true }
    LaunchedEffect(datasetKey, isActiveList, activeHeadId, resumeBaseline.epoch) {
        if (!synchronousGateInProgress) return@LaunchedEffect
        delay(CHAT_LIST_HEAD_INPUT_GATE_MILLIS)
        synchronousGateInProgress = false
    }

    // ChatListActiveHeadScrollEffect settles a correction the stop froze before this frame's layout.
    return !resumeBaseline.active && (synchronousGateInProgress || scrollCorrectionInProgress)
}

/**
 * Active on-list head promotion: pairs [chatListRowMotion] with
 * animated scroll correction when [shouldSnapChatListForHeadReorder] fires.
 * Dataset, gesture and demotion fences belong to this single viewport owner.
 */
@Suppress("FunctionNaming", "LongParameterList", "LongMethod") // One collector owns every head-motion path.
@Composable
internal fun ChatListActiveHeadScrollEffect(
    listState: LazyListState,
    activeHeadId: String?,
    pinnedOrder: List<String> = emptyList(),
    datasetKey: ChatListDatasetKey,
    isActiveList: Boolean,
    userHeadDemotion: ChatListHeadDemotion? = null,
    userHeadDemotionSettled: Boolean = false,
    userHeadDemotionTargetIndex: Int? = null,
    viewportGeneration: () -> Long = { 0L },
    userGestureGeneration: () -> Long = viewportGeneration,
    onUserHeadDemotionConsumed: (ChatListHeadDemotion) -> Unit = {},
    onHeadReorderInProgressChange: (Boolean) -> Unit = {},
    resumeBaseline: ChatListResumeBaseline = ChatListResumeBaseline.None,
) {
    chatListViewportAnchorEffect(
        listState = listState,
        datasetKey = datasetKey,
        userHeadDemotion = userHeadDemotion,
        userHeadDemotionSettled = userHeadDemotionSettled,
        userHeadDemotionTargetIndex = userHeadDemotionTargetIndex,
        viewportGeneration = viewportGeneration,
        onConsumed = onUserHeadDemotionConsumed,
    )
    val liveHeadMotionState by
        rememberUpdatedState(
            ChatListHeadMotionState(
                activeHeadId = activeHeadId,
                pinnedOrder = pinnedOrder,
                userGestureGeneration = userGestureGeneration(),
                resumeBaseline = resumeBaseline.active,
                resumeEpoch = resumeBaseline.epoch,
            ),
        )
    chatListHeadAnchorForMeasure(listState, activeHeadId, pinnedOrder, datasetKey, isActiveList, resumeBaseline.active)
    val liveProgressCallback by rememberUpdatedState(onHeadReorderInProgressChange)
    val runningCorrection = remember(listState, datasetKey, isActiveList) { ChatListHeadCorrectionRef() }
    SideEffect {
        // Runs before this frame's measure: a correction the stop froze ends at the top now, so
        // the first resumed frame is settled and takes taps (#3780).
        if (resumeBaseline.active) {
            runningCorrection.job?.takeIf { it.isActive }?.let { frozen ->
                frozen.cancel()
                listState.requestScrollToItem(0)
                liveProgressCallback(false)
            }
        }
    }
    // A filter replacement restarts this collector and clears its previous-head
    // snapshot. LazyColumn keeps any still-valid keyed scroll anchor; unlike an
    // incoming-message promotion, the replacement never launches scroll motion.
    LaunchedEffect(listState, datasetKey, isActiveList) {
        var correctionJob: Job? = null
        var correctionSerial = 0L
        var correctionGestureGeneration: Long? = null
        try {
            var previous: ChatListHeadScrollSnapshot? = null
            snapshotFlow {
                val headMotionState = liveHeadMotionState
                val correctionOwnsViewport =
                    correctionJob?.isActive == true &&
                        correctionGestureGeneration == headMotionState.userGestureGeneration
                ChatListHeadScrollSnapshot(
                    headId = headMotionState.activeHeadId,
                    pinnedOrder = headMotionState.pinnedOrder,
                    firstVisibleItemIndex = listState.firstVisibleItemIndex,
                    isScrollInProgress = listState.isScrollInProgress && !correctionOwnsViewport,
                    correctionOwnsViewport = correctionOwnsViewport,
                    resumeBaseline = headMotionState.resumeBaseline,
                    resumeEpoch = headMotionState.resumeEpoch,
                )
            }.collect { current ->
                // The epoch also catches a return whose short-lived baseline this conflated flow skipped.
                val resumed = current.resumeBaseline || previous?.resumeEpoch?.let { it != current.resumeEpoch } == true
                if (resumed) {
                    // Finish a correction the stop froze; its cleanup releases the gate. Hidden
                    // promotions never animate: chatListHeadAnchorForMeasure places them before layout (#3780).
                    correctionJob?.takeIf { it.isActive }?.let { frozen ->
                        frozen.cancel()
                        listState.requestScrollToItem(0)
                    }
                } else if (shouldCorrectHeadScroll(previous, current, isActiveList)) {
                    correctionSerial += 1L
                    val serial = correctionSerial
                    correctionGestureGeneration = liveHeadMotionState.userGestureGeneration
                    correctionJob?.cancel()
                    liveProgressCallback(true)
                    correctionJob =
                        launchHeadScrollCorrection(
                            listState,
                            isCurrent = { serial == correctionSerial },
                            onProgress = { liveProgressCallback(it) },
                        )
                    runningCorrection.job = correctionJob
                }
                previous = current
            }
        } finally {
            correctionJob?.cancel()
            liveProgressCallback(false)
        }
    }
}

private class ChatListHeadCorrectionRef {
    var job: Job? = null
}

/** Runs one traced correction; superseded cleanup cannot release its successor's input gate. */
private fun CoroutineScope.launchHeadScrollCorrection(
    listState: LazyListState,
    isCurrent: () -> Boolean,
    onProgress: (Boolean) -> Unit,
): Job =
    launch {
        try {
            tracedPagingSection("WhiteNoise.chatList.head.correction") {
                listState.animateScrollToItem(0)
            }
        } finally {
            // The composition-owned gate retains the minimum input window.
            if (isCurrent()) onProgress(false)
        }
    }

internal const val CHAT_LIST_MEMBERSHIP_FADE_MILLIS = 120
internal const val CHAT_LIST_ROW_PLACEMENT_MILLIS = 240
internal const val CHAT_LIST_HEAD_INPUT_GATE_MILLIS = 500L
