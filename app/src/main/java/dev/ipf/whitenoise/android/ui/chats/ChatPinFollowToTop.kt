package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import dev.ipf.whitenoise.android.state.ChatListBatchCommand
import dev.ipf.whitenoise.android.state.ChatListBatchOutcome
import dev.ipf.whitenoise.android.state.ChatListBatchResult
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One confirmed explicit pin's request to show the pinned block from the absolute list top (#3555).
 *
 * The request is presentation-owned: it names the dataset and the user-drag generation it was issued
 * for, so a folder/query/account change or a later drag retires it instead of moving another viewport.
 */
internal data class ChatPinFollowRequest(
    val requestId: Long,
    val chatIds: Set<String>,
    val datasetKey: ChatListDatasetKey,
    val userGestureGeneration: Long,
)

/** The list dataset and drag generation an explicit pin started from. */
internal data class ChatPinFollowScope(
    val datasetKey: ChatListDatasetKey,
    val userGestureGeneration: Long,
)

/**
 * Holds at most one pending follow for one controller/account/runtime lifetime. The screen refreshes
 * [currentScope] after each composition; an action captures it when the user acts, so a pin that
 * commits after the reader changed folder, query or account cannot move the replacement viewport.
 */
@Stable
internal class ChatPinFollowOwner {
    private var nextRequestId = 0L

    /** Reader for the last committed dataset and the current drag generation. */
    var scopeSource: (() -> ChatPinFollowScope)? = null

    /** The scope a single or batch pin captures when the user invokes it. */
    val currentScope: ChatPinFollowScope? get() = scopeSource?.invoke()

    /** The one follow still waiting for its projection, or null. */
    var request by mutableStateOf<ChatPinFollowRequest?>(null)
        private set

    /** Records confirmed pins for [scope]; a later confirmation replaces an earlier unconsumed one. */
    fun issue(
        scope: ChatPinFollowScope?,
        chatIds: Set<String>,
    ) {
        if (scope == null || chatIds.isEmpty()) return
        nextRequestId += 1L
        request =
            ChatPinFollowRequest(
                requestId = nextRequestId,
                chatIds = chatIds.mapTo(mutableSetOf(), ::chatPinFollowId),
                datasetKey = scope.datasetKey,
                userGestureGeneration = scope.userGestureGeneration,
            )
    }

    /** Clears [consumed] unless a newer confirmation already replaced it. */
    fun consume(consumed: ChatPinFollowRequest) {
        if (request == consumed) request = null
    }
}

/** Batch outcomes are keyed by lowercase group id; rows may carry either case. */
internal fun chatPinFollowId(id: String): String = id.lowercase(java.util.Locale.ROOT)

/**
 * Reads, from snapshot state, whether the head window one return installed has reached the list. A
 * backward page published during the return can change the rows first, so row changes alone prove nothing.
 */
internal fun interface ChatPinFollowHeadPresented {
    /** True once the installed head frame, or a newer one, is what the list shows. */
    fun presented(): Boolean

    /**
     * True once a frame newer than the one this return reported is shown, or its window set is gone. A stale
     * answer reports the frame already on screen, so a retry before this would resend the same cursor.
     */
    fun superseded(): Boolean = false
}

/** What a pending follow request should do with the current presentation. */
internal enum class ChatPinFollowStep { WAIT, FOLLOW, RETIRE }

/**
 * Pins this batch attempt confirmed that [previous] had not, so a Check of an earlier attempt or an
 * identical redelivered result never replays the follow. Only a PIN batch's CHANGED outcomes count:
 * failed, unconfirmed, unstarted and already-pinned targets never invent a successful pin.
 */
internal fun newlyConfirmedPins(
    command: ChatListBatchCommand,
    previous: ChatListBatchResult?,
    attempt: ChatListBatchResult?,
): Set<String> {
    if (command != ChatListBatchCommand.PIN || attempt == null) return emptySet()
    val alreadyConfirmed =
        previous
            ?.outcomes
            ?.filterValues { it == ChatListBatchOutcome.CHANGED }
            ?.keys
            .orEmpty()
    return attempt.outcomes
        .filterValues { it == ChatListBatchOutcome.CHANGED }
        .keys
        .minus(alreadyConfirmed)
}

/**
 * Retires a request once its dataset or drag generation is gone, waits while a followed chat still
 * shows as unpinned or other list motion owns the viewport, and follows otherwise. A chat the current
 * filter excludes does not hold the request: the list still returns to its own top.
 */
internal fun chatPinFollowStep(
    request: ChatPinFollowRequest,
    datasetKey: ChatListDatasetKey,
    userGestureGeneration: Long,
    unpinnedVisibleIds: Set<String>,
    motionSettled: Boolean,
): ChatPinFollowStep =
    when {
        request.datasetKey != datasetKey || request.userGestureGeneration != userGestureGeneration ->
            ChatPinFollowStep.RETIRE
        request.chatIds.any { chatPinFollowId(it) in unpinnedVisibleIds } || !motionSettled -> ChatPinFollowStep.WAIT
        else -> ChatPinFollowStep.FOLLOW
    }

/**
 * Consumes [request] once: after the projection shows the pinned rows and head motion settles, runs
 * the jump-to-top button's bounded scroll and window return, then finishes at item zero, offset zero.
 * Motion uses the list's animated scroll, so the system animation scale applies as it does for the
 * button. [onScrollStarted] marks each programmatic move for the head-motion owner.
 *
 * When the bounded window had earlier rows, [returnWindowToTop] reports the frame to wait for — the head
 * frame it installed, or the live window's current frame when a newer one already won or MDK answered stale —
 * and the follow waits until that frame is presented, bounded by a timeout. While the installed window
 * still has earlier rows, the return is retried a bounded number of times, each retry only after a newer
 * window frame arrives, so a stale answer does not leave the snap on a shifted window's first row. If the
 * window is still shifted once those bounded tries end, the follow snaps to what is shown but keeps the
 * request: the next newer frame starts another round, and only a frame without earlier rows, a missing
 * live window or retirement ends it. A null report means no live window remains, so the follow settles on
 * what is shown.
 *
 * A dataset or drag change retires the request at any point: the follow job is cancelled at once, so an old
 * pin's animation stops and it never starts a window return or a snap after retirement. A native return already
 * in flight still completes in MDK, and the receive loop applies its frame. A retired or cancelled follow still
 * consumes the request.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList") // Effect composable; one request plus the live gates it reads.
internal fun ChatPinFollowToTopEffect(
    listState: LazyListState,
    request: ChatPinFollowRequest?,
    datasetKey: ChatListDatasetKey,
    userGestureGeneration: () -> Long,
    unpinnedVisibleIds: Set<String>,
    motionSettled: Boolean,
    hasEarlierRows: () -> Boolean,
    returnWindowToTop: suspend () -> ChatPinFollowHeadPresented?,
    onScrollStarted: () -> Unit,
    onConsumed: (ChatPinFollowRequest) -> Unit,
) {
    val liveDatasetKey by rememberUpdatedState(datasetKey)
    val liveGestureGeneration by rememberUpdatedState(userGestureGeneration)
    val liveUnpinnedIds by rememberUpdatedState(unpinnedVisibleIds)
    val liveMotionSettled by rememberUpdatedState(motionSettled)
    val liveHasEarlierRows by rememberUpdatedState(hasEarlierRows)
    val liveReturnWindowToTop by rememberUpdatedState(returnWindowToTop)
    val liveScrollStarted by rememberUpdatedState(onScrollStarted)
    val liveConsumed by rememberUpdatedState(onConsumed)
    LaunchedEffect(listState, request) {
        val pending = request ?: return@LaunchedEffect

        /** This request's step against the live dataset, drag generation, pinned rows and list motion. */
        fun step() =
            chatPinFollowStep(
                request = pending,
                datasetKey = liveDatasetKey,
                userGestureGeneration = liveGestureGeneration(),
                unpinnedVisibleIds = liveUnpinnedIds,
                motionSettled = liveMotionSettled && !listState.isScrollInProgress,
            )

        /** True once the request's dataset or drag generation is gone. */
        fun retired() = step() == ChatPinFollowStep.RETIRE
        try {
            if (snapshotFlow(::step).first { it != ChatPinFollowStep.WAIT } == ChatPinFollowStep.FOLLOW) {
                coroutineScope {
                    val follow =
                        launch {
                            followPinnedBlockToTop(
                                listState = listState,
                                retired = ::retired,
                                hasEarlierRows = { liveHasEarlierRows() },
                                returnWindowToTop = { liveReturnWindowToTop() },
                                onScrollStarted = { liveScrollStarted() },
                            )
                        }
                    // The list keeps its state across folder and query changes, so the follow must stop the moment
                    // its dataset or drag generation goes, not only at its next check.
                    val retirement = launch { snapshotFlow(::retired).first { it }.also { follow.cancel() } }
                    follow.join()
                    retirement.cancel()
                }
            }
        } finally {
            liveConsumed(pending)
        }
    }
}

/**
 * Scrolls [listState] to the top, returns a shifted window to its head — retrying while a stale or racing answer
 * leaves earlier rows installed — and snaps to item zero, offset zero unless the request [retired] meanwhile. A
 * window still shifted after the bounded tries parks the follow until a newer frame, which starts another round.
 */
private suspend fun followPinnedBlockToTop(
    listState: LazyListState,
    retired: () -> Boolean,
    hasEarlierRows: () -> Boolean,
    returnWindowToTop: suspend () -> ChatPinFollowHeadPresented?,
    onScrollStarted: () -> Unit,
) {
    onScrollStarted()
    if (listState.firstVisibleItemIndex > CHAT_PIN_FOLLOW_SNAP_INDEX) {
        listState.scrollToItem(CHAT_PIN_FOLLOW_SNAP_INDEX)
    }
    listState.animateScrollToItem(0)
    val windowWasShifted = hasEarlierRows()
    var shifted = if (windowWasShifted) returnShiftedWindowToHead(retired, hasEarlierRows, returnWindowToTop) else null
    settleAtTop(listState, windowWasShifted, retired, onScrollStarted)
    while (shifted != null && !retired()) {
        // Parked rather than consumed: the request still owns the viewport, so the next frame resumes the return.
        val parked = shifted
        snapshotFlow { parked.superseded() || retired() }.first { it }
        shifted = if (hasEarlierRows()) returnShiftedWindowToHead(retired, hasEarlierRows, returnWindowToTop) else null
        settleAtTop(listState, force = true, retired, onScrollStarted)
    }
}

/** After the list measures what it now holds, snaps to item zero, offset zero when [force]d or not already there. */
private suspend fun settleAtTop(
    listState: LazyListState,
    force: Boolean,
    retired: () -> Boolean,
    onScrollStarted: () -> Unit,
) {
    withFrameNanos { }
    val atTop = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
    if ((force || !atTop) && !retired()) {
        onScrollStarted()
        listState.scrollToItem(0)
    }
}

/**
 * Returns a shifted window to its head within [CHAT_PIN_FOLLOW_RETURN_ATTEMPTS] tries, waiting for each answer's
 * frame to be presented. A stale answer leaves the window shifted on the frame it already showed, so the next try
 * is spent only after a newer frame arrives — resending the same cursor would be refused again at once. Reports the
 * last answer while earlier rows remain, or null once the head is shown or no live window remains.
 */
private suspend fun returnShiftedWindowToHead(
    retired: () -> Boolean,
    hasEarlierRows: () -> Boolean,
    returnWindowToTop: suspend () -> ChatPinFollowHeadPresented?,
): ChatPinFollowHeadPresented? {
    var attempts = 0
    var head: ChatPinFollowHeadPresented? = null
    var retry = true
    while (retry && !retired()) {
        attempts += 1
        val answer = returnWindowToTop()
        head = answer
        // The restored head is published by the controller's debounced recompute, not on this frame.
        if (answer != null) awaitOrRetired(retired) { answer.presented() }
        retry = answer != null &&
            attempts < CHAT_PIN_FOLLOW_RETURN_ATTEMPTS &&
            hasEarlierRows() &&
            awaitOrRetired(retired) { answer.superseded() } &&
            hasEarlierRows()
    }
    return head?.takeIf { hasEarlierRows() }
}

/** Waits, bounded, until [condition] holds or the request [retired]; true only when [condition] held. */
private suspend fun awaitOrRetired(
    retired: () -> Boolean,
    condition: () -> Boolean,
): Boolean =
    withTimeoutOrNull(CHAT_PIN_FOLLOW_WINDOW_TIMEOUT_MILLIS) {
        snapshotFlow { condition() || retired() }.first { it }
    } != null &&
        !retired()

/** Same near-top snap as the jump-to-top button, so a deep follow animates only the final rows. */
private const val CHAT_PIN_FOLLOW_SNAP_INDEX = 10

/** Returns tried while a stale or racing answer leaves the presented window with earlier rows. */
private const val CHAT_PIN_FOLLOW_RETURN_ATTEMPTS = 3

/** Upper bound on each wait for a returned frame, so a missing one ends the round instead of holding the snap. */
private const val CHAT_PIN_FOLLOW_WINDOW_TIMEOUT_MILLIS = 1_000L
