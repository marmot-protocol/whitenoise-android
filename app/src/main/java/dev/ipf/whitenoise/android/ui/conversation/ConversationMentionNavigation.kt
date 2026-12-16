package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import dev.ipf.whitenoise.android.ui.theme.Dimens
import kotlin.math.ceil
import kotlin.math.floor

/** Breathing room left between the top transcript fade's opaque edge and a landed mention bubble. */
internal val MENTION_JUMP_FADE_GAP: Dp = Dimens.spaceSm

/** Minimum opaque height kept below a landed mention's top before dropping the extra fade gap. */
private val MENTION_JUMP_MIN_OPAQUE_BODY: Dp = Dimens.spaceXxl

/**
 * Mention top clearance from the painted fade geometry: the opaque top edge plus [fadeGapPx] when
 * enough opaque height remains below it for the opening text. As the clear viewport tightens below
 * [minReadableBelowTopPx], clearance shrinks gradually toward zero so a cramped viewport prefers
 * the closest readable position instead of hiding the opening text behind the composer.
 */
internal fun mentionFadeTopClearancePx(
    opaqueRangePx: ClosedFloatingPointRange<Float>?,
    clearViewportHeightPx: Int,
    fadeGapPx: Int,
    minReadableBelowTopPx: Int,
): Int {
    val fadePx = activeTopFadePx(opaqueRangePx, clearViewportHeightPx)
    if (fadePx <= 0 || opaqueRangePx == null) return 0
    val opaqueBottomPx = floor(opaqueRangePx.endInclusive).toInt().coerceAtMost(clearViewportHeightPx)
    val desiredClearance = fadePx + fadeGapPx.coerceAtLeast(0)
    val maxClearance = (opaqueBottomPx - minReadableBelowTopPx.coerceAtLeast(0)).coerceAtLeast(0)
    return minOf(desiredClearance, maxClearance)
}

/** The active painted top fade height in px, or zero when no fade or no opaque interval is present. */
internal fun activeTopFadePx(
    opaqueRangePx: ClosedFloatingPointRange<Float>?,
    clearViewportHeightPx: Int,
): Int {
    if (opaqueRangePx == null || clearViewportHeightPx <= 0) return 0
    val fadePx = ceil(opaqueRangePx.start).toInt().coerceAtLeast(0)
    val opaqueBottomPx = floor(opaqueRangePx.endInclusive).toInt().coerceAtMost(clearViewportHeightPx)
    return if (fadePx > 0 && opaqueBottomPx > fadePx) fadePx else 0
}

/**
 * Applies the transcript's painted top-fade geometry to [base] for an unread-mention landing.
 *
 * Destination clearance projects whether older history sits above the target so the animated
 * approach and the final measured check agree even when starting from the oldest edge. The
 * natural-tail check uses the fade currently painted at that boundary. Notification and live-append
 * landings keep [readingStartLayout] directly so their placement policies stay independent.
 */
internal fun ConversationTimelineViewport.withMentionFadeClearance(
    base: ConversationMentionJumpLayout,
    density: Density,
): ConversationMentionJumpLayout {
    val paintHeightPx = paintHeightPx.toFloat()
    val clearViewportHeightPx = (base.viewportEndOffsetPx - base.viewportStartOffsetPx).coerceAtLeast(0)
    val destinationOpaque = edgeFade.opaqueRangePx(paintHeightPx, topFadeActive = base.hasOlderNeighbour)
    val currentOpaque = edgeFade.opaqueRangePx(paintHeightPx)
    val fadeGapPx = with(density) { MENTION_JUMP_FADE_GAP.roundToPx() }
    val minReadablePx = with(density) { MENTION_JUMP_MIN_OPAQUE_BODY.roundToPx() }
    return base.copy(
        topClearancePx = mentionFadeTopClearancePx(destinationOpaque, clearViewportHeightPx, fadeGapPx, minReadablePx),
        activeTopFadePx = activeTopFadePx(currentOpaque, clearViewportHeightPx),
        destinationTopFadePx = activeTopFadePx(destinationOpaque, clearViewportHeightPx),
        isAtOldestEdge = isAtOldestEdge,
        tailDistancePx = tailDistancePx,
    )
}

/** Mention reading-start geometry for [index], keeping the bubble below any active top fade. */
internal fun ConversationTimelineViewport.mentionReadingStartLayout(
    index: Int,
    density: Density,
    cachedItemHeightPx: Int? = null,
): ConversationMentionJumpLayout = withMentionFadeClearance(readingStartLayout(index, cachedItemHeightPx), density)

/**
 * Whether a finished navigation landing rests at the real newest edge. It takes the native newest-edge clamp, not
 * the tolerant near-bottom reading used for gestures, because a landing can reach its reading start while part of
 * the tail is still clipped and must keep that position. The last loaded row of a window that still has newer
 * pages is not the edge either, so tail following and the dropped leave snapshot wait until they load.
 */
internal fun conversationLandingAtNewestEdge(
    atNaturalTail: Boolean,
    hasMoreAfter: Boolean,
): Boolean = atNaturalTail && !hasMoreAfter

/**
 * Keeps the approach and measured correction in one latest-wins, distance-bounded command. This thin
 * wrapper binds the shared [settleReadingStart] core to the mention reason and its animated approach.
 */
internal suspend fun ConversationScrollCoordinator.jumpToMentionReadingStart(
    targetMessageId: String,
    resolveTargetIndex: () -> Int?,
    readLayout: (Int) -> ConversationMentionJumpLayout,
    awaitLayout: suspend () -> Unit = { withFrameNanos { } },
    onCompleted: () -> Unit = {},
): Boolean {
    val result =
        settleReadingStart(
            targetMessageId = targetMessageId,
            reason = ConversationScrollReason.Mention,
            probe =
                ConversationReadingStartProbe(
                    resolveTargetIndex,
                    readLayout,
                    awaitLayout,
                ),
            approach = ConversationReadingStartApproach.Animated,
        )
    if (result.commandCompleted) onCompleted()
    return result.reached
}
