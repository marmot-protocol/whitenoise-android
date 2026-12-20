package dev.ipf.whitenoise.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownListItemFfi
import dev.ipf.whitenoise.android.core.nostrEventRepeatRevision
import dev.ipf.whitenoise.android.ui.conversation.messages.bubbleCollapseOverflowProbePx
import dev.ipf.whitenoise.android.ui.theme.Dimens
import kotlin.math.floor

private const val HEADING_LEVEL_COUNT = 6
private val MARKDOWN_TIGHT_LIST_SPACING = 2.dp
private val MARKDOWN_DIVIDER_MIN_HEIGHT = 1.dp

/** Shared empty array so nested `MarkdownBlockList` calls keep a stable `remember` key. */
internal val EMPTY_BLANK_LINES = ByteArray(0)

/** Authored blank lines beyond the single one the paragraph gap already represents. */
internal fun markdownExtraBlankLines(
    blankLinesBefore: ByteArray,
    sourceIndex: Int?,
): Int {
    val raw = sourceIndex?.let { blankLinesBefore.getOrNull(it) }?.toInt() ?: return 0
    return (raw - 1).coerceIn(0, MARKDOWN_MAX_EXTRA_BLANK_LINES)
}

/**
 * Spacer height for [extraBlankLines] additional authored blank lines.
 *
 * The spacer is a `Column` child, so inserting it adds a *second* arrangement
 * gap between the two blocks (block -> spacing -> spacer -> spacing -> block). The
 * spacer therefore subtracts one [MARKDOWN_BLOCK_SPACING] so the total gap grows
 * by exactly [MARKDOWN_BLANK_LINE_HEIGHT] per extra line and stays linear —
 * without it the first extra line would cost one whole spacing more than each
 * one after it.
 */
internal fun markdownBlankRunSpacerHeight(extraBlankLines: Int): Dp =
    (MARKDOWN_BLANK_LINE_HEIGHT * extraBlankLines - MARKDOWN_BLOCK_SPACING).coerceAtLeast(0.dp)

/**
 * Density- and typography-derived pixel lower bounds used to budget collapsed Markdown composition.
 *
 * Every height field uses a strict floor (`floor(px)`), so a message whose rendered height fits
 * within [maxBodyHeightPx] is never cut while a taller message stops composing once its visible
 * prefix is guaranteed to exceed the collapsed viewport plus one overflow-probe line.
 */
internal data class MarkdownCollapseMetrics(
    val maxBodyHeightPx: Int,
    val overflowProbePx: Int,
    val bodyLargeLinePx: Int,
    val bodyMediumLinePx: Int,
    val headingLinePx: List<Int>,
    val blockSpacingPx: Int,
    val blankLineHeightPx: Int,
    val tightListSpacingPx: Int,
    val codeVerticalPaddingPx: Int,
    val tableRowSpacingPx: Int,
    val dividerHeightPx: Int,
) {
    /** Height past which subsequent siblings sit strictly below the collapsed clip rect. */
    val targetHeightPx: Int = maxBodyHeightPx.saturatingAdd(overflowProbePx)

    /** Strict lower bound for the vertical gap inserted before a non-first drawn block. */
    fun gapBeforeBlockPx(extraBlankLines: Int): Int {
        if (extraBlankLines <= 0) return blockSpacingPx
        val spacerPx = (blankLineHeightPx.saturatingMul(extraBlankLines) - blockSpacingPx).coerceAtLeast(0)
        return blockSpacingPx.saturatingAdd(spacerPx).saturatingAdd(blockSpacingPx)
    }
}

/** Remaining vertical height budget threaded through collapsed Markdown containers. */
internal data class MarkdownCollapseBudget(
    val metrics: MarkdownCollapseMetrics,
    val remainingHeightPx: Int,
    val representedEventIds: Set<String> = emptySet(),
) {
    /** Returns the remaining budget after [consumedPx] of preceding sibling content. */
    fun remainingAfter(consumedPx: Int): MarkdownCollapseBudget {
        val next = (remainingHeightPx - consumedPx).coerceAtLeast(0)
        return copy(remainingHeightPx = next)
    }
}

/** Prefix of grouped blocks to compose for a collapsed container, plus per-group consumed offsets. */
internal data class MarkdownCollapsedBlockWindow(
    val groupCount: Int,
    val cutByCollapse: Boolean,
    val consumedBeforeGroupPx: List<Int>,
)

/** Prefix of list items to compose for a collapsed list, plus per-item consumed offsets. */
internal data class MarkdownCollapsedListWindow(
    val itemCount: Int,
    val cutByCollapse: Boolean,
    val consumedBeforeItemPx: List<Int>,
)

/** Builds [MarkdownCollapseMetrics] from [maxBodyHeight], [density], and [typography]. */
internal fun markdownCollapseMetrics(
    maxBodyHeight: Dp,
    density: Density,
    typography: Typography,
): MarkdownCollapseMetrics =
    with(density) {
        val maxBodyHeightPx = maxBodyHeight.roundToPx().coerceAtLeast(0)
        MarkdownCollapseMetrics(
            maxBodyHeightPx = maxBodyHeightPx,
            overflowProbePx = bubbleCollapseOverflowProbePx(maxBodyHeightPx),
            bodyLargeLinePx = minLineHeightPx(typography.bodyLarge),
            bodyMediumLinePx = minLineHeightPx(typography.bodyMedium),
            headingLinePx = List(HEADING_LEVEL_COUNT) { minLineHeightPx(markdownHeadingTextStyle(it + 1, typography)) },
            blockSpacingPx = floor(MARKDOWN_BLOCK_SPACING.toPx()).toInt().coerceAtLeast(0),
            blankLineHeightPx = floor(MARKDOWN_BLANK_LINE_HEIGHT.toPx()).toInt().coerceAtLeast(0),
            tightListSpacingPx = floor(MARKDOWN_TIGHT_LIST_SPACING.toPx()).toInt().coerceAtLeast(0),
            codeVerticalPaddingPx = floor((Dimens.spaceSm * 2).toPx()).toInt().coerceAtLeast(0),
            tableRowSpacingPx = floor(MARKDOWN_TABLE_ROW_SPACING.toPx()).toInt().coerceAtLeast(0),
            dividerHeightPx = floor(MARKDOWN_DIVIDER_MIN_HEIGHT.toPx()).toInt().coerceAtLeast(0),
        )
    }

/** Remembers a top-level [MarkdownCollapseBudget] when [maxBodyHeight] is active, or null when expanded. */
@Composable
internal fun rememberMarkdownCollapseBudget(
    maxBodyHeight: Dp?,
    representedEventIds: Set<String> = emptySet(),
): MarkdownCollapseBudget? {
    if (maxBodyHeight == null) return null
    val density = LocalDensity.current
    val typography = MaterialTheme.typography
    return remember(maxBodyHeight, density, typography, representedEventIds) {
        val metrics = markdownCollapseMetrics(maxBodyHeight, density, typography)
        MarkdownCollapseBudget(
            metrics = metrics,
            remainingHeightPx = metrics.targetHeightPx,
            representedEventIds = representedEventIds,
        )
    }
}

/**
 * Remembers whether collapsing [document] to [maxBodyHeight] cuts any top-level or nested block/item.
 * Callers use this to force the collapsed "Read more" affordance even if a custom font measures shorter.
 */
@Composable
internal fun rememberMarkdownCollapsedCut(
    document: MarkdownDocumentFfi?,
    maxBodyHeight: Dp?,
    representedEventIds: Set<String>,
): Boolean {
    val budget = if (document != null) rememberMarkdownCollapseBudget(maxBodyHeight, representedEventIds) else null
    if (document == null || budget == null) return false
    val repeatRevision = nostrEventRepeatRevision(representedEventIds)
    return remember(document, budget, repeatRevision) {
        markdownDocumentCutByCollapseBudget(document, budget)
    }
}

/** Computes the prefix of grouped blocks needed to fill [budget] at [depth]. */
internal fun markdownCollapsedBlockWindow(
    grouped: MarkdownGroupedBlocks,
    skipped: List<Boolean>,
    blankLinesBefore: ByteArray,
    depth: Int,
    budget: MarkdownCollapseBudget?,
): MarkdownCollapsedBlockWindow {
    val groups = grouped.groups
    if (budget == null || groups.isEmpty()) {
        return MarkdownCollapsedBlockWindow(groups.size, cutByCollapse = false, consumedBeforeGroupPx = emptyList())
    }
    val consumedBefore = IntArray(groups.size)
    var accumulatedPx = 0
    var drawnCount = 0
    var cutIndex = -1
    for (index in groups.indices) {
        if (!skipped.getOrElse(index) { false }) {
            if (drawnCount > 0 && accumulatedPx > budget.remainingHeightPx) {
                cutIndex = index
                break
            }
            if (drawnCount > 0) {
                val extraBlankLines = markdownExtraBlankLines(blankLinesBefore, grouped.sourceIndices.getOrNull(index))
                accumulatedPx = accumulatedPx.saturatingAdd(budget.metrics.gapBeforeBlockPx(extraBlankLines))
            }
            consumedBefore[index] = accumulatedPx
            val remaining = (budget.remainingHeightPx - accumulatedPx).coerceAtLeast(0)
            accumulatedPx =
                accumulatedPx.saturatingAdd(
                    renderGroupMinHeightPx(groups[index], depth, budget, stopAfterPx = remaining),
                )
            drawnCount++
        }
    }
    val count = if (cutIndex >= 0) cutIndex else groups.size
    return MarkdownCollapsedBlockWindow(
        groupCount = count,
        cutByCollapse = cutIndex >= 0,
        consumedBeforeGroupPx = consumedBefore.toList(),
    )
}

/** Computes the prefix of visible list items needed to fill [budget]. */
internal fun markdownCollapsedListWindow(
    block: MarkdownBlockFfi.ListBlock,
    visibleItems: List<MarkdownListItemFfi>,
    depth: Int,
    budget: MarkdownCollapseBudget?,
): MarkdownCollapsedListWindow {
    if (budget == null || visibleItems.isEmpty()) {
        return MarkdownCollapsedListWindow(visibleItems.size, cutByCollapse = false, consumedBeforeItemPx = emptyList())
    }
    val metrics = budget.metrics
    val itemSpacingPx = if (block.tight) metrics.tightListSpacingPx else metrics.blockSpacingPx
    val consumedBefore = ArrayList<Int>(visibleItems.size)
    var accumulatedPx = 0
    var cutIndex = -1
    for (index in visibleItems.indices) {
        if (index > 0 && accumulatedPx > budget.remainingHeightPx) {
            cutIndex = index
            break
        }
        if (index > 0) accumulatedPx = accumulatedPx.saturatingAdd(itemSpacingPx)
        consumedBefore += accumulatedPx
        val remaining = (budget.remainingHeightPx - accumulatedPx).coerceAtLeast(0)
        val itemBodyPx =
            blockListMinHeightPx(
                blocks = visibleItems[index].blocks,
                blankLinesBefore = EMPTY_BLANK_LINES,
                depth = depth + 1,
                budget = budget,
                stopAfterPx = remaining,
            )
        accumulatedPx = accumulatedPx.saturatingAdd(maxOf(metrics.bodyLargeLinePx, itemBodyPx))
    }
    val count = if (cutIndex >= 0) cutIndex else visibleItems.size
    return MarkdownCollapsedListWindow(count, cutByCollapse = cutIndex >= 0, consumedBeforeItemPx = consumedBefore)
}

/** Reports whether applying [budget] cuts any visible top-level or nested block/item of [document]. */
internal fun markdownDocumentCutByCollapseBudget(
    document: MarkdownDocumentFfi,
    budget: MarkdownCollapseBudget,
): Boolean = blockListCutByCollapse(document.blocks, document.blankLinesBefore, depth = 0, budget = budget)
