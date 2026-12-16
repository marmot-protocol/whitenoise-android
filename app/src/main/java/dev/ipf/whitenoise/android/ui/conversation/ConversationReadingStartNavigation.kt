package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.withFrameNanos
import dev.ipf.whitenoise.android.core.ReplyNavigation
import dev.ipf.whitenoise.android.state.tracedPagingSection

private const val MAX_READING_START_LAYOUT_CORRECTIONS = 3

/** Offsets within this many pixels of the settled one are measurement rounding, not a reader's scroll. */
private const val MOVED_OFFSET_TOLERANCE_PX = 1

/**
 * Measured reverse-list coordinates, not a second timeline or protocol-state cache. Shared by the mention
 * button and notification landing through the reading-start settle.
 */
internal data class ConversationMentionJumpLayout(
    val viewportEndOffsetPx: Int,
    val itemHeightPx: Int?,
    val estimatedItemHeightPx: Int? = null,
    val itemOffsetPx: Int? = null,
    val viewportStartOffsetPx: Int = 0,
    val isAtNaturalTail: Boolean = false,
    val itemSpacingPx: Int = 0,
    val hasOlderNeighbour: Boolean = true,
    val topClearancePx: Int = 0,
    val activeTopFadePx: Int = 0,
    val destinationTopFadePx: Int = activeTopFadePx,
    val isAtOldestEdge: Boolean = false,
    val tailDistancePx: Int? = null,
    val leadingSenderGapPx: Int = 0,
) {
    private val targetReadingEndOffsetPx: Int
        get() = viewportEndOffsetPx - topClearancePx.coerceAtLeast(0)

    val isMeasured: Boolean
        get() = viewportEndOffsetPx > 0 && itemHeightPx != null && itemHeightPx > 0

    /** A requested offset alone cannot prove success when the native list clamps at its tail. */
    val isAtReadingStart: Boolean
        get() =
            itemOffsetPx == null ||
                (
                    isMeasured &&
                        kotlin.math.abs(itemOffsetPx + requireNotNull(itemHeightPx) - targetReadingEndOffsetPx) <= 1
                )

    val readingStartOffset: Int
        get() {
            val height = itemHeightPx ?: estimatedItemHeightPx
            if (viewportEndOffsetPx <= 0 || height == null || height <= 0) return 0
            return if (topClearancePx <= 0) {
                ReplyNavigation.readingStartScrollOffset(viewportEndOffsetPx, height)
            } else {
                height - targetReadingEndOffsetPx
            }
        }

    /**
     * The offset that puts the target's older neighbour just past the target reading top. Its newest edge
     * is the target's reading start, so this lands that start without knowing the target's height.
     */
    val olderNeighbourReadingStartOffset: Int
        get() = -(targetReadingEndOffsetPx + itemSpacingPx)

    /** A clamped target is readable without inventing blank space below the newest row. */
    val isFullyVisibleAtNaturalTail: Boolean
        get() {
            val offset = itemOffsetPx ?: return false
            val height = itemHeightPx ?: return false
            val contentHeight = height - leadingSenderGapPx.coerceIn(0, height)
            return isAtNaturalTail &&
                isMeasured &&
                offset >= viewportStartOffsetPx &&
                offset + contentHeight <= viewportEndOffsetPx - activeTopFadePx.coerceAtLeast(0)
        }

    /**
     * True when stopping at [topClearancePx] left the list just short of the natural tail while moving the
     * remaining [tailDistancePx] keeps the target's bubble clear of the destination top fade and its row bottom
     * clear of the composer.
     */
    val canSettleAtNaturalTail: Boolean
        get() {
            val distance = tailDistancePx ?: return false
            val offset = itemOffsetPx ?: return false
            val height = itemHeightPx ?: return false
            val contentHeight = height - leadingSenderGapPx.coerceIn(0, height)
            val destinationFadePx = maxOf(activeTopFadePx, destinationTopFadePx).coerceAtLeast(0)
            return !isAtNaturalTail &&
                topClearancePx > 0 &&
                isMeasured &&
                distance > 0 &&
                offset + distance >= viewportStartOffsetPx &&
                offset + contentHeight + distance <= viewportEndOffsetPx - destinationFadePx
        }

    /**
     * A target whose older history fits within [topClearancePx] clamps at the oldest edge without adding blank
     * history. No older history remains beyond the top, so the top fade is inactive and the row is readable there.
     */
    val isClampedAtOldestEdge: Boolean
        get() =
            isAtOldestEdge &&
                topClearancePx > 0 &&
                activeTopFadePx <= 0 &&
                isMeasured &&
                itemOffsetPx != null &&
                itemOffsetPx + requireNotNull(itemHeightPx) in
                (targetReadingEndOffsetPx - 1)..(viewportEndOffsetPx + 1)
}

/**
 * The complete measured geometry a reading-start settle needs for [index]: the clear viewport end, the row's size
 * and offset. Mention and notification navigation accept a fully visible
 * native tail clamp instead of reserving empty runway.
 * [cachedItemHeightPx] is a height seen earlier for an unmeasured row.
 */
internal fun ConversationTimelineViewport.readingStartLayout(
    index: Int,
    cachedItemHeightPx: Int? = null,
): ConversationMentionJumpLayout {
    val layout = readingLayoutInfo()
    val row = layout.visibleItemsInfo.firstOrNull { it.index == index }
    return ConversationMentionJumpLayout(
        viewportEndOffsetPx = layout.viewportEndOffset,
        itemHeightPx = row?.size,
        estimatedItemHeightPx =
            cachedItemHeightPx ?: ReplyNavigation.estimateItemHeightPx(layout.visibleItemsInfo.map { it.size }),
        itemOffsetPx = row?.offset,
        viewportStartOffsetPx = layout.viewportStartOffset,
        isAtNaturalTail = isAtNaturalTail,
        itemSpacingPx = layout.mainAxisItemSpacing,
        hasOlderNeighbour = index + 1 < layout.totalItemsCount,
        isAtOldestEdge = isAtOldestEdge,
        tailDistancePx = tailDistancePx,
        leadingSenderGapPx = row?.let { senderGapMeasurements[it.key] } ?: 0,
    )
}

/** The reversed-list write that put one message's reading start at the top of the clear viewport. */
internal data class ConversationReadingStartPlacement(
    val index: Int,
    val offsetPx: Int,
)

/**
 * Live list access for one reading-start target. The index is resolved by message identity on every
 * read, so header or page changes while a command is suspended cannot leave a stale row behind.
 * [traceSections] stays on for the mention button, whose benchmark budgets read those sections.
 */
internal data class ConversationReadingStartProbe(
    val resolveTargetIndex: () -> Int?,
    val readLayout: (Int) -> ConversationMentionJumpLayout,
    val awaitLayout: suspend () -> Unit = { withFrameNanos { } },
    val traceSections: Boolean = true,
)

/** How a reading-start settle reaches the row before it validates fresh geometry. */
internal sealed interface ConversationReadingStartApproach {
    /** Snaps near a far row, then animates the last few rows, as the visible mention button does. */
    data object Animated : ConversationReadingStartApproach

    /** One non-animated write for a transcript that is still hidden, so the first reveal is on target. */
    data object Instant : ConversationReadingStartApproach

    /** Starts from a row already reached, so a geometry change only pays for the correction it needs. */
    data class InPlace(
        val placement: ConversationReadingStartPlacement,
    ) : ConversationReadingStartApproach
}

/** Whether the command ran to completion and where it left the row, when the geometry was measurable. */
internal data class ConversationReadingStartResult(
    val commandCompleted: Boolean,
    val placement: ConversationReadingStartPlacement?,
) {
    val reached: Boolean
        get() = commandCompleted && placement != null
}

/**
 * The settle core shared by the mention button and notification landing: reach the row, then keep
 * correcting against fresh signed reverse-list geometry until its reading start sits at the top,
 * or a target is fully visible at the natural newest boundary without extra padding.
 * One latest-wins command owns the whole sequence under [reason], so a drag or newer navigation
 * cancels it before a stale correction can be written.
 */
internal suspend fun ConversationScrollCoordinator.settleReadingStart(
    targetMessageId: String,
    reason: ConversationScrollReason,
    probe: ConversationReadingStartProbe,
    approach: ConversationReadingStartApproach,
    resultingMode: ConversationScrollMode? = null,
): ConversationReadingStartResult {
    var placement: ConversationReadingStartPlacement? = null
    val completed =
        programmaticJump(targetMessageId, reason, resultingMode) {
            placement = placeReadingStart(probe, approach)
        }
    return ConversationReadingStartResult(completed, placement)
}

/**
 * Reaches the row, repairs an estimate that overshot a collapsed row, then validates measured geometry. The live
 * incoming-append landing runs it inside its own tail command, so the tail write and the reading-start correction
 * share one latest-wins owner.
 */
@Suppress("ReturnCount") // Guard clauses keep the ordered approach, repair and validation steps explicit.
internal suspend fun ConversationScrollCoordinator.ConversationScrollCommandScope.placeReadingStart(
    probe: ConversationReadingStartProbe,
    approach: ConversationReadingStartApproach,
): ConversationReadingStartPlacement? {
    var placement = approachReadingStart(probe, approach) ?: return null
    if (approach !is ConversationReadingStartApproach.InPlace) {
        probe.traced(ConversationMentionJumpTrace.LAYOUT) { probe.awaitLayout() }
    }
    var measuredIndex = probe.resolveTargetIndex() ?: return null
    var measuredLayout = probe.readLayout(measuredIndex)
    // An expanded-row estimate can overshoot a now-collapsed row entirely.
    // Reach its newest edge once without the estimate, then measure afresh.
    if (!measuredLayout.isMeasured && measuredLayout.viewportEndOffsetPx > 0 && placement.offsetPx != 0) {
        probe.traced(ConversationMentionJumpTrace.CORRECTION) { scrollToItem(measuredIndex, 0) }
        placement = ConversationReadingStartPlacement(measuredIndex, 0)
        probe.traced(ConversationMentionJumpTrace.LAYOUT) { probe.awaitLayout() }
        measuredIndex = probe.resolveTargetIndex() ?: return null
        measuredLayout = probe.readLayout(measuredIndex)
    }
    if (!measuredLayout.isMeasured) return null
    return settleReadingStartLayout(probe, placement)
}

/** Performs the first write for [approach] and reports it, or null when the row cannot be reached. */
@Suppress("ReturnCount") // Guard clauses keep the in-place, resolution and write outcomes explicit.
private suspend fun ConversationScrollCoordinator.ConversationScrollCommandScope.approachReadingStart(
    probe: ConversationReadingStartProbe,
    approach: ConversationReadingStartApproach,
): ConversationReadingStartPlacement? {
    if (approach is ConversationReadingStartApproach.InPlace) return approach.placement
    val index = probe.resolveTargetIndex() ?: return null
    val initialLayout = probe.readLayout(index)
    if (
        initialLayout.topClearancePx > 0 &&
        (initialLayout.isFullyVisibleAtNaturalTail || initialLayout.isClampedAtOldestEdge)
    ) {
        return ConversationReadingStartPlacement(index, -requireNotNull(initialLayout.itemOffsetPx))
    }
    val offset = initialLayout.readingStartOffset
    var placedIndex = index
    var placedOffset = offset
    var viaOlderNeighbour = false
    val reached =
        if (approach is ConversationReadingStartApproach.Animated) {
            probe.traced(ConversationMentionJumpTrace.APPROACH) {
                animateScrollToItem(
                    index,
                    offset,
                    traceMentionJump = probe.traceSections,
                    resolveIndex = probe.resolveTargetIndex,
                    resolveDestination = { resolved ->
                        placedIndex = resolved
                        val layout = probe.readLayout(resolved)
                        placedOffset = layout.readingStartOffset
                        // From older history, every laid-out row is older than the target; from the newest
                        // side with an unmeasured fade-cleared target, stopping on the older neighbour's newest
                        // edge likewise lands the target's reading start without relying on an estimated height.
                        viaOlderNeighbour =
                            (firstVisibleItemIndex > resolved || (!layout.isMeasured && layout.topClearancePx > 0)) &&
                            layout.hasOlderNeighbour &&
                            layout.viewportEndOffsetPx > 0
                        if (viaOlderNeighbour) {
                            resolved + 1 to layout.olderNeighbourReadingStartOffset
                        } else {
                            resolved to placedOffset
                        }
                    },
                )
            }
        } else {
            scrollToItem(index, offset)
            true
        }
    // The target is laid out now, so record its measured reading start as the write it received.
    if (reached && viaOlderNeighbour) placedOffset = probe.readLayout(placedIndex).readingStartOffset
    return ConversationReadingStartPlacement(placedIndex, placedOffset).takeIf { reached }
}

/** Pairs the current logical index with measured geometry, rejecting targets absent from the viewport. */
private fun resolveMeasuredLayout(probe: ConversationReadingStartProbe): Pair<Int, ConversationMentionJumpLayout>? =
    probe.resolveTargetIndex()?.let { index ->
        probe.readLayout(index).takeIf { it.isMeasured }?.let { index to it }
    }

/** A corrective write can remeasure an animating row; validate its fresh geometry before success. */
private suspend fun ConversationScrollCoordinator.ConversationScrollCommandScope.settleReadingStartLayout(
    probe: ConversationReadingStartProbe,
    initial: ConversationReadingStartPlacement,
): ConversationReadingStartPlacement? {
    var placement = initial
    var attempt = 0
    var reached = false
    while (attempt <= MAX_READING_START_LAYOUT_CORRECTIONS && !reached) {
        val measured = resolveMeasuredLayout(probe) ?: break
        val (index, layout) = measured
        if (layout.isFullyVisibleAtNaturalTail || layout.isClampedAtOldestEdge) {
            // The requested offset may have clamped at a transcript boundary. Keep the actual
            // coordinate so a resize or saved restore cannot replay the overshoot.
            placement = ConversationReadingStartPlacement(index, -requireNotNull(layout.itemOffsetPx))
            reached = true
        } else if (layout.canSettleAtNaturalTail && attempt < MAX_READING_START_LAYOUT_CORRECTIONS) {
            // The approach stopped inside the extra fade gap just short of the newest edge; pull the
            // remaining pixels to the natural tail so the bubble keeps natural spacing and tail following.
            probe.traced(ConversationMentionJumpTrace.CORRECTION) { scrollToItem(0, 0) }
            placement = ConversationReadingStartPlacement(0, 0)
            probe.traced(ConversationMentionJumpTrace.LAYOUT) { probe.awaitLayout() }
        } else if (
            index == placement.index &&
            layout.readingStartOffset == placement.offsetPx &&
            layout.isAtReadingStart
        ) {
            reached = true
        } else if (attempt < MAX_READING_START_LAYOUT_CORRECTIONS) {
            probe.traced(ConversationMentionJumpTrace.CORRECTION) {
                scrollToItem(index, layout.readingStartOffset)
            }
            placement = ConversationReadingStartPlacement(index, layout.readingStartOffset)
            probe.traced(ConversationMentionJumpTrace.LAYOUT) { probe.awaitLayout() }
        }
        attempt++
    }
    return placement.takeIf { reached }
}

/** Wraps [block] in a paging trace section only for callers whose benchmarks read the mention sections. */
private inline fun <T> ConversationReadingStartProbe.traced(
    name: String,
    block: () -> T,
): T = if (traceSections) tracedPagingSection(name, block) else block()

/**
 * A notification landing's reading-start ownership. It lives beside the viewport owner so a viewport
 * or row-height change reruns the same measured settle, instead of reapplying the pixel offset that
 * was correct only for the geometry it was written under, until a gesture or newer command changes
 * the scroll intent this record was captured against. Scrolling the message out of view by an input that
 * is not a drag, such as an accessibility scroll action, a wheel or a key, leaves the intent in place but
 * reports no geometry, so it cannot trigger a settle.
 */
internal class ConversationReadingStartIntent(
    private val anchor: ConversationScrollAnchor,
    private val probe: ConversationReadingStartProbe,
    private var placement: ConversationReadingStartPlacement,
    private var intentRevision: Long,
) {
    val targetMessageId: String?
        get() = anchor.messageId

    /** Where the target row sat in the list when the landing last settled, the baseline for [readerMoved]. */
    private var settledItemOffsetPx: Int? = readItemOffsetPx()

    /** The target row's current list offset, or null while it is not laid out. */
    private fun readItemOffsetPx(): Int? = probe.resolveTargetIndex()?.let(probe.readLayout)?.itemOffsetPx

    /** True while no gesture, command or restore has replaced the intent this landing settled. */
    fun isCurrent(coordinator: ConversationScrollCoordinator) = coordinator.intentToken.revision == intentRevision

    /**
     * Fresh viewport end and measured row height for the target, the inputs that decide its reading start.
     * It is null while the row is not laid out, which includes a user scrolling it out of view by any input,
     * not only a touch drag. Only a change in measured geometry may rerun the settle, so leaving the landed
     * message is never answered by pulling the list back to it. A row that scrolls back into view at a different
     * height is settled once, to its own reading start, and any gesture or newer command retires the intent. The
     * intent is deliberately not retired when the row merely leaves the viewport, because the keyboard and layout
     * churn also move it, and the late-media correction a landing needs would be lost with it.
     */
    fun geometry(): Pair<Int, Int>? {
        val layout = probe.resolveTargetIndex()?.let(probe.readLayout)
        val itemHeight = layout?.itemHeightPx ?: return null
        return layout.viewportEndOffsetPx to itemHeight
    }

    /** True when the reader scrolled the landed row out of view or only partway, by any input. */
    fun readerLeft(): Boolean = geometry() == null || readerMoved()

    /**
     * Whether the reader moved the list since the landing last settled, by an input that raises no drag, such as a
     * wheel, a key or an accessibility scroll action. A row that merely grows or a viewport that resizes keeps its
     * offset from the list's start edge, so only a scroll changes it while the intent is still current. Without a
     * baseline there is nothing to compare, so the first reading becomes the baseline.
     */
    fun readerMoved(): Boolean {
        val now = readItemOffsetPx() ?: return false
        val before = settledItemOffsetPx
        if (before == null) settledItemOffsetPx = now
        return before != null && kotlin.math.abs(now - before) > MOVED_OFFSET_TOLERANCE_PX
    }

    /**
     * Reruns the shared settle against current geometry and records the new placement as the durable
     * reading anchor. A gesture or newer command that wins the race leaves its own intent untouched.
     */
    suspend fun resettle(coordinator: ConversationScrollCoordinator): Boolean {
        val before = coordinator.intentToken.revision
        val result =
            coordinator.settleReadingStart(
                targetMessageId = requireNotNull(anchor.messageId),
                reason = ConversationScrollReason.ViewportChange,
                probe = probe,
                approach = ConversationReadingStartApproach.InPlace(placement),
            )
        val placed = result.placement
        if (placed != null && coordinator.intentToken.revision == before) {
            if (placed != placement) {
                placement = placed
                coordinator.settleReadingAt(anchor.copy(listIndex = placed.index, pixelOffset = placed.offsetPx))
                intentRevision = coordinator.intentToken.revision
            }
            settledItemOffsetPx = readItemOffsetPx()
        }
        return result.commandCompleted
    }
}
