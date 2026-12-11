package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.geometry.Rect
import kotlin.math.roundToInt

internal sealed interface TtsFollowViewportDecision {
    data object Stay : TtsFollowViewportDecision

    data class ScrollToItemOffset(
        val offset: Int,
    ) : TtsFollowViewportDecision
}

/** Sentence anchor geometry independent of LazyColumn lifetime and recycling. */
internal object TtsFollowViewport {
    /**
     * Decides whether a measured sentence stays still or scrolls so its top aligns with [viewportStart].
     * A sentence already fully inside `[viewportStart, viewportEnd]` stays put unless [anchorAtTop] is set.
     */
    @Suppress("ReturnCount", "UnusedParameter", "UNUSED_PARAMETER")
    fun decide(
        viewportStart: Int,
        viewportEnd: Int,
        itemOffset: Int,
        sentenceTop: Int,
        sentenceBottom: Int,
        direction: TtsFollowDirection,
        anchorAtTop: Boolean,
        reverseLayout: Boolean = false,
    ): TtsFollowViewportDecision {
        if (viewportEnd <= viewportStart || sentenceBottom <= sentenceTop) {
            return TtsFollowViewportDecision.Stay
        }
        if (!anchorAtTop && sentenceTop >= viewportStart && sentenceBottom <= viewportEnd) {
            return TtsFollowViewportDecision.Stay
        }
        // A sentence that is not already fully visible goes to the top of the
        // viewport, whatever clipped it. Moving by the bottom overflow instead
        // leaves the sentence hugging the bottom edge, where the next few words
        // clip again immediately and the reader chases the text down the
        // screen. Direction is intentionally irrelevant: reverse navigation
        // should not revive the old bottom/middle-band contract.
        val offset =
            if (reverseLayout) {
                // Reversed offsets start at the row's bottom. In window coordinates the
                // native item request is clearTop - measuredSentenceTop - itemOffset.
                viewportStart - sentenceTop - itemOffset
            } else {
                sentenceTop - itemOffset - viewportStart
            }
        return TtsFollowViewportDecision.ScrollToItemOffset(offset)
    }

    /** Equal-fraction row estimate retained only for provisional remount positioning. */
    fun targetItemScrollOffset(
        viewportSize: Int,
        itemSize: Int,
        sentenceIndex: Int,
        sentenceCount: Int,
    ): Int {
        if (viewportSize <= 0) return 0
        val count = sentenceCount.coerceAtLeast(1)
        val index = sentenceIndex.coerceIn(0, count - 1)
        val sentenceOffsetInItem = itemSize.coerceAtLeast(0) * (index.toDouble() / count)
        return sentenceOffsetInItem.roundToInt()
    }
}

/**
 * Computes a provisional remount offset for an offscreen target row from its previously measured
 * height [measuredItemHeightPx]. When the row is taller than [viewportSize], estimates the active
 * sentence's scroll offset in reversed or forward layout so tall messages land near the target
 * sentence without a double-jump flicker. Returns `0` when [measuredItemHeightPx] is unavailable
 * or fits within [viewportSize].
 */
internal fun provisionalFollowOffset(
    viewportSize: Int,
    measuredItemHeightPx: Int?,
    target: ConversationTtsFollowTarget,
    reverseLayout: Boolean = true,
): Int {
    if (viewportSize <= 0 || measuredItemHeightPx == null || measuredItemHeightPx <= viewportSize) {
        return 0
    }
    val count = target.sentenceCount.coerceAtLeast(1)
    val index = target.sentenceIndex.coerceIn(0, count - 1)
    val maxOffset = measuredItemHeightPx - viewportSize
    val rawOffset =
        if (reverseLayout) {
            (measuredItemHeightPx * (1.0 - index.toDouble() / count)) - viewportSize
        } else {
            measuredItemHeightPx * (index.toDouble() / count)
        }
    return rawOffset.roundToInt().coerceIn(0, maxOffset)
}

/**
 * Brings an offscreen target row into composition using a provisional offset when a measured height
 * is known, falling back immediately to offset `0` if a stale estimate overshoots a compact row.
 */
@Suppress("LongParameterList")
internal suspend fun ConversationScrollCoordinator.ConversationScrollCommandScope.prepositionOffscreenTarget(
    viewportSize: Int,
    measuredItemHeightPx: Int?,
    target: ConversationTtsFollowTarget,
    reverseLayout: Boolean,
    itemKey: Any,
    targetIndex: Int,
    listState: LazyListState,
    resolveTargetIndex: () -> Int?,
): Boolean {
    val provisionalOffset =
        provisionalFollowOffset(
            viewportSize = viewportSize,
            measuredItemHeightPx = measuredItemHeightPx,
            target = target,
            reverseLayout = reverseLayout,
        )
    if (!animateScrollToItem(targetIndex, provisionalOffset, resolveIndex = resolveTargetIndex)) {
        return false
    }
    return if (provisionalOffset != 0 && listState.layoutInfo.visibleItemsInfo.none { it.key == itemKey }) {
        val resolvedIndex = resolveTargetIndex()
        if (resolvedIndex != null) {
            scrollToItem(resolvedIndex, 0)
            true
        } else {
            false
        }
    } else {
        true
    }
}

/** Inputs required to recompute a live scroll destination mid-animation. */
internal data class TtsLiveFollowContext(
    val target: ConversationTtsFollowTarget,
    val direction: TtsFollowDirection,
    val anchorAtTop: Boolean,
    val itemKey: Any,
    val listState: LazyListState,
    val timelineViewport: ConversationTimelineViewport?,
    val sentenceLayouts: ConversationTtsSentenceLayoutRegistry,
)

/** Translates measured window bounds into viewport-relative offsets and delegates to [TtsFollowViewport.decide]. */
@Suppress("LongParameterList")
internal fun decideForMeasuredSentence(
    viewportStart: Int,
    viewportEnd: Int,
    itemOffset: Int,
    sentenceBounds: Rect,
    viewportWindowTop: Float,
    direction: TtsFollowDirection,
    anchorAtTop: Boolean,
    reverseLayout: Boolean,
): TtsFollowViewportDecision =
    TtsFollowViewport.decide(
        viewportStart = viewportStart,
        viewportEnd = viewportEnd,
        itemOffset = itemOffset,
        sentenceTop = (sentenceBounds.top - viewportWindowTop).roundToInt() + viewportStart,
        sentenceBottom = (sentenceBounds.bottom - viewportWindowTop).roundToInt() + viewportStart,
        direction = direction,
        anchorAtTop = anchorAtTop,
        reverseLayout = reverseLayout,
    )

/** Resolves the live animation target, keeping the current scroll position when the sentence is already settled. */
internal fun resolveLiveFollowDestination(
    resolvedIndex: Int,
    fallbackOffset: Int,
    context: TtsLiveFollowContext,
): Pair<Int, Int> =
    when (val live = recomputeFollowDecision(context)) {
        is TtsFollowViewportDecision.ScrollToItemOffset -> resolvedIndex to live.offset
        TtsFollowViewportDecision.Stay ->
            context.listState.firstVisibleItemIndex to context.listState.firstVisibleItemScrollOffset
        null -> resolvedIndex to fallbackOffset
    }

/** Recomputes the follow decision against current measured sentence and viewport bounds, or null if unavailable. */
@Suppress("ReturnCount")
internal fun recomputeFollowDecision(context: TtsLiveFollowContext): TtsFollowViewportDecision? {
    val sentenceBounds = context.sentenceLayouts.completeSentenceBounds(context.target) ?: return null
    val viewportBounds = context.sentenceLayouts.viewportBoundsInWindow ?: return null
    val layoutInfo = context.timelineViewport?.readingLayoutInfo() ?: context.listState.layoutInfo
    val visibleTarget = layoutInfo.visibleItemsInfo.firstOrNull { it.key == context.itemKey } ?: return null
    val viewportStart = layoutInfo.viewportStartOffset
    val viewportEnd =
        viewportStart +
            viewportBounds.height
                .roundToInt()
                .coerceAtMost(layoutInfo.viewportEndOffset - viewportStart)
    return decideForMeasuredSentence(
        viewportStart = viewportStart,
        viewportEnd = viewportEnd,
        itemOffset = visibleTarget.offset,
        sentenceBounds = sentenceBounds,
        viewportWindowTop = viewportBounds.top,
        direction = context.direction,
        anchorAtTop = context.anchorAtTop,
        reverseLayout = layoutInfo.reverseLayout,
    )
}
