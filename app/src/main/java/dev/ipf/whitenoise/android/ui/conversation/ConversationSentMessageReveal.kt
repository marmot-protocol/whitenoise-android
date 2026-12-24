package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationPagingOrigin
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.ensureWindowFollowsLatest
import dev.ipf.whitenoise.android.ui.navigation.LocalFloatingDictationClearance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** The previous newest key must still immediately precede the newly appended sends. */
private fun List<TimelineMessage>.previousTailForPendingAppend(previousNewestId: String): TimelineMessage? {
    val newest = lastOrNull()
    if (newest?.isPendingSend != true || newest.presentationId == previousNewestId) return null
    return (lastIndex - 1 downTo 0)
        .asSequence()
        .map(::get)
        .firstOrNull { it.presentationId == previousNewestId || !it.isPendingSend }
        ?.takeIf { it.presentationId == previousNewestId }
}

/** Pins a new optimistic row before the next measure can retain the previous newest key. */
@Composable
@Suppress("FunctionNaming")
internal fun RequestAcceptedSendTailOnFirstMeasure(
    coordinator: ConversationScrollCoordinator,
    timeline: List<TimelineMessage>,
    routeCanPresentSend: Boolean,
    tailIndex: Int,
    replacesPlacedReadingStart: (TimelineMessage) -> Boolean,
) {
    val newestId = timeline.lastOrNull()?.presentationId
    val observed = remember(coordinator) { mutableStateOf(newestId) }
    val floatingDictation = LocalFloatingDictationClearance.current > 0.dp
    SideEffect {
        val previousTail = observed.value?.let(timeline::previousTailForPendingAppend)
        // Keep the append available if the route or capsule is still entering.
        if (previousTail != null && (!routeCanPresentSend || !floatingDictation)) return@SideEffect
        observed.value = newestId
        if (previousTail != null) {
            coordinator.requestNewestTailOnNextMeasure(tailIndex, replacesPlacedReadingStart(previousTail))
        }
    }
}

/**
 * Reveals the latest rendered row only after the controller has published the
 * optimistic send.
 *
 * Every accepted send snaps to the physical tail, including sends from older
 * history. Prepare the authoritative newest window before resolving its row,
 * then keep resolving that live tail while the bottom input finishes measuring.
 * A newer gesture or navigation still cancels the coordinator-owned transaction.
 */
internal suspend fun ConversationScrollCoordinator.revealSentAtLiveTail(
    controller: ConversationController,
    captureLayout: ((tailIndex: Int) -> ConversationTailLayout)? = null,
    awaitFrame: suspend () -> Unit = { withFrameNanos { } },
): Boolean =
    revealSentAtLiveTail(
        prepareLatest = controller::prepareNewestEdgeForSend,
        resolveTailIndex = {
            val renderedTimelineSize = controller.visibleConversationTimeline().size
            val pendingAttachmentCount = controller.liveCollectionTimeline().pendingRows.size
            conversationTimelineTailListIndex(
                timelineSize = renderedTimelineSize,
                trailingRowCount =
                    controller.conversationTrailingRowCount(renderedTimelineSize, pendingAttachmentCount),
                hasPendingAttachments = pendingAttachmentCount > 0,
            ) ?: 0
        },
        captureLayout = captureLayout,
        awaitFrame = awaitFrame,
    )

/**
 * Testable send-reveal transaction whose tail resolver remains live while the
 * optimistic row and bottom input finish measuring.
 */
internal suspend fun ConversationScrollCoordinator.revealSentAtLiveTail(
    prepareLatest: suspend () -> Boolean = { true },
    resolveTailIndex: () -> Int,
    captureLayout: ((tailIndex: Int) -> ConversationTailLayout)? = null,
    awaitFrame: suspend () -> Unit = { withFrameNanos { } },
): Boolean {
    val revealed =
        programmaticJump(
            targetMessageId = null,
            reason = ConversationScrollReason.Send,
            resultingMode = ConversationScrollMode.FollowingTail,
        ) {
            if (!prepareLatest()) {
                throw CancellationException("Conversation newest edge was not available after send")
            }
            // The controller replacement is synchronous, but the reversed
            // LazyColumn needs one frame to install that newest window before
            // index zero denotes the physical conversation tail.
            awaitFrame()
            scrollToTail(resolveTailIndex())
        }
    if (!revealed || captureLayout == null) return revealed

    // Dictation completion can dismiss its controls after the optimistic row
    // has entered the list. Keep the accepted-send owner alive across that
    // bounded bottom-geometry transition so the final bubble settles above the
    // measured composer rather than behind a stale one-frame inset.
    settleTailAfterLayoutChange(
        resolveTailIndex = resolveTailIndex,
        captureLayout = { captureLayout(resolveTailIndex()) },
        reason = ConversationScrollReason.Send,
        maxSettleFrames = SEND_TAIL_LAYOUT_SETTLE_FRAMES,
        minimumSettleFrames = SEND_TAIL_MINIMUM_SETTLE_FRAMES,
        settleTrigger = ConversationTailSettleTrigger.BottomGeometry,
        requireTailClearance = true,
        awaitFrame = awaitFrame,
    )
    return revealed
}

private const val SEND_TAIL_LAYOUT_SETTLE_FRAMES = 24
private const val SEND_TAIL_MINIMUM_SETTLE_FRAMES = 8

/**
 * Prepares the newest edge for a send's reveal (#4805). Under the window guard, after any park in flight, a parked
 * window returns to the latest; when that return is not answered, or newer rows remain, the bounded forward recovery
 * still runs, and the reveal is ready only once the window follows the latest with nothing after it.
 */
internal suspend fun ConversationController.prepareNewestEdgeForSend(): Boolean {
    val following = ensureWindowFollowsLatest(warmEventCards = false)
    return (following && !hasMoreAfterTimeline) ||
        // The reveal follows a send rather than a request for newer pages, so a window the engine cannot answer
        // recovers quietly instead of reporting a paging failure (#2764).
        (
            loadToNewestEdge(ConversationPagingOrigin.AUTOMATIC, warmEventCards = false) &&
                ensureWindowFollowsLatest(warmEventCards = false)
        )
}

/** Follows the transcript tail after a send handoff and records its first visible frame. */
internal fun launchSendReveal(
    controller: ConversationController,
    navigationState: ConversationNavigationState,
    scope: CoroutineScope,
    scrollCoordinator: ConversationScrollCoordinator,
    timelineViewport: ConversationTimelineViewport,
) {
    navigationState.cancelForSend() // A send ends a search return or jump still paging (#4224).
    val visibilityAttempts = controller.claimVisibleHostAttempts()
    val revealJob =
        scope.launch {
            var terminalOutcomeRecorded = false
            try {
                val revealed =
                    scrollCoordinator.revealSentAtLiveTail(
                        controller = controller,
                        captureLayout = { tailIndex ->
                            val layoutInfo = timelineViewport.readingLayoutInfo()
                            val tailInfo = layoutInfo.visibleItemsInfo.firstOrNull { it.index == tailIndex }
                            ConversationTailLayout(
                                lastRowHeightPx = tailInfo?.size,
                                tailOffsetPx = tailInfo?.offset,
                                tailSizePx = tailInfo?.size,
                                viewportStartOffsetPx = layoutInfo.viewportStartOffset,
                                viewportEndOffsetPx = layoutInfo.viewportEndOffset,
                                beforeContentPaddingPx = layoutInfo.beforeContentPadding,
                                viewportSizePx = layoutInfo.viewportSize.height,
                                measuredTailKey = tailInfo?.key,
                            )
                        },
                    )
                if (revealed) {
                    // A send accepted before the first page stays hidden until that page draws with it.
                    snapshotFlow { controller.hasPublishedAuthoritativeTimeline }.first { it }
                    // The reveal can mutate the list during its frame callback; the next full
                    // frame is the first boundary that proves the optimistic row was drawn.
                    repeat(2) { withFrameNanos { } }
                    visibilityAttempts.success()
                } else {
                    visibilityAttempts.cancel()
                }
                terminalOutcomeRecorded = true
            } finally {
                if (!terminalOutcomeRecorded) visibilityAttempts.cancel()
            }
        }
    // A launch into an already-cancelled scope never executes its body, so keep the claimed
    // attempts from leaking when the conversation leaves composition at the same instant.
    revealJob.invokeOnCompletion { failure ->
        if (failure != null) visibilityAttempts.cancel()
    }
}
