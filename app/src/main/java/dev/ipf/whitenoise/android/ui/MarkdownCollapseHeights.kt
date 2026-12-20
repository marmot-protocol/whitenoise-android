package dev.ipf.whitenoise.android.ui

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import kotlin.math.floor

private const val MAX_SATURATED_HEIGHT_PX = Int.MAX_VALUE / 2

/**
 * Strict lower bound on rendered lines of a [MarkdownBlockFfi.CodeBlock], capped at [maxLines].
 * Commits newlines only when followed by a guaranteed-preserved character so trailing newlines
 * trimmed after sanitization never inflate the count.
 */
internal fun codeBlockMinLineCount(
    content: String,
    maxLines: Int = Int.MAX_VALUE,
): Int {
    if (maxLines <= 1) return 1
    var lines = 1
    var pendingNewlines = 0
    for (index in content.indices) {
        val ch = content[index]
        if (ch == '\n') {
            pendingNewlines++
        } else if (ch in '!'..'~' || ch.isLetterOrDigit()) {
            lines = lines.saturatingAdd(pendingNewlines)
            pendingNewlines = 0
            if (lines >= maxLines) {
                lines = maxLines
                break
            }
        }
    }
    return lines
}

/** Walks [blocks] with the same cut rules as `MarkdownBlockList` to detect any omitted sibling. */
internal fun blockListCutByCollapse(
    blocks: List<MarkdownBlockFfi>,
    blankLinesBefore: ByteArray,
    depth: Int,
    budget: MarkdownCollapseBudget,
): Boolean {
    val visibleBlocks = markdownVisibleSiblings(blocks)
    val grouped = groupMarkdownDetailsBlocksWithSource(visibleBlocks)
    val skipped =
        if (depth == 0 && budget.representedEventIds.isNotEmpty()) {
            grouped.groups.map { group -> group.onlyRepeatsRepresentedEvents(budget.representedEventIds) }
        } else {
            emptyList()
        }
    val window = markdownCollapsedBlockWindow(grouped, skipped, blankLinesBefore, depth, budget)
    var cut = window.cutByCollapse
    var index = 0
    while (!cut && index < window.groupCount) {
        if (!skipped.getOrElse(index) { false }) {
            val childBudget = budget.remainingAfter(window.consumedBeforeGroupPx.getOrElse(index) { 0 })
            cut = renderGroupCutByCollapse(grouped.groups[index], depth, childBudget)
        }
        index++
    }
    return cut
}

/** Checks whether a rendered [group] cuts any of its own nested blocks or list items under [budget]. */
private fun renderGroupCutByCollapse(
    group: MarkdownRenderGroup,
    depth: Int,
    budget: MarkdownCollapseBudget,
): Boolean {
    val block = if (markdownDepthExceeded(depth)) null else (group as? MarkdownRenderGroup.Plain)?.block
    return when (block) {
        is MarkdownBlockFfi.BlockQuote ->
            blockListCutByCollapse(block.blocks, EMPTY_BLANK_LINES, depth + 1, budget)
        is MarkdownBlockFfi.ListBlock -> {
            val visibleItems = markdownVisibleSiblings(block.items)
            val window = markdownCollapsedListWindow(block, visibleItems, depth, budget)
            window.cutByCollapse ||
                (0 until window.itemCount).any { idx ->
                    val itemBudget = budget.remainingAfter(window.consumedBeforeItemPx.getOrElse(idx) { 0 })
                    blockListCutByCollapse(visibleItems[idx].blocks, EMPTY_BLANK_LINES, depth + 1, itemBudget)
                }
        }
        else -> false
    }
}

/** Strict pixel lower bound for one [MarkdownRenderGroup], short-circuiting past [stopAfterPx]. */
@Suppress("CyclomaticComplexMethod")
internal fun renderGroupMinHeightPx(
    group: MarkdownRenderGroup,
    depth: Int,
    budget: MarkdownCollapseBudget,
    stopAfterPx: Int,
): Int {
    val metrics = budget.metrics
    val block = (group as? MarkdownRenderGroup.Plain)?.block
    if (block == null || markdownDepthExceeded(depth)) return metrics.bodyLargeLinePx
    return when (block) {
        is MarkdownBlockFfi.Paragraph -> {
            val linePx = metrics.bodyLargeLinePx
            if (markdownDetailsSection(block.inlines) != null) {
                linePx
            } else {
                val maxLines = if (linePx <= 0) 1 else (stopAfterPx / linePx) + 2
                inlineMinLineCount(block.inlines, budget.representedEventIds, maxLines).saturatingMul(linePx)
            }
        }
        is MarkdownBlockFfi.Heading -> {
            val levelIndex = (block.level.toInt() - 1).coerceIn(0, metrics.headingLinePx.lastIndex)
            val linePx = metrics.headingLinePx[levelIndex]
            val maxLines = if (linePx <= 0) 1 else (stopAfterPx / linePx) + 2
            inlineMinLineCount(block.inlines, budget.representedEventIds, maxLines).saturatingMul(linePx)
        }
        MarkdownBlockFfi.ThematicBreak -> metrics.dividerHeightPx
        is MarkdownBlockFfi.CodeBlock -> {
            val linePx = metrics.bodyMediumLinePx
            val maxLines = if (linePx <= 0) 1 else (stopAfterPx / linePx) + 2
            val codePx = codeBlockMinLineCount(block.content, maxLines).saturatingMul(linePx)
            metrics.codeVerticalPaddingPx.saturatingAdd(codePx)
        }
        is MarkdownBlockFfi.MathBlock -> metrics.codeVerticalPaddingPx.saturatingAdd(metrics.bodyMediumLinePx)
        // A user can toggle `<details>` closed at any time, so only the summary row is guaranteed height.
        is MarkdownBlockFfi.Details -> metrics.bodyLargeLinePx
        is MarkdownBlockFfi.BlockQuote ->
            blockListMinHeightPx(block.blocks, EMPTY_BLANK_LINES, depth + 1, budget, stopAfterPx)
        is MarkdownBlockFfi.ListBlock -> listBlockMinHeightPx(block, depth, budget, stopAfterPx)
        is MarkdownBlockFfi.Table -> tableMinHeightPx(block, metrics)
    }
}

/** Strict pixel lower bound for a nested block list, short-circuiting past [stopAfterPx]. */
internal fun blockListMinHeightPx(
    blocks: List<MarkdownBlockFfi>,
    blankLinesBefore: ByteArray,
    depth: Int,
    budget: MarkdownCollapseBudget,
    stopAfterPx: Int,
): Int {
    val visibleBlocks = markdownVisibleSiblings(blocks)
    val grouped = groupMarkdownDetailsBlocksWithSource(visibleBlocks)
    var accumulatedPx = 0
    var drawnCount = 0
    for (index in grouped.groups.indices) {
        val group = grouped.groups[index]
        val skipped =
            depth == 0 &&
                budget.representedEventIds.isNotEmpty() &&
                group.onlyRepeatsRepresentedEvents(budget.representedEventIds)
        if (skipped) continue
        if (drawnCount > 0) {
            val extraBlankLines = markdownExtraBlankLines(blankLinesBefore, grouped.sourceIndices.getOrNull(index))
            accumulatedPx = accumulatedPx.saturatingAdd(budget.metrics.gapBeforeBlockPx(extraBlankLines))
        }
        val remaining = (stopAfterPx - accumulatedPx).coerceAtLeast(0)
        accumulatedPx = accumulatedPx.saturatingAdd(renderGroupMinHeightPx(group, depth, budget, remaining))
        drawnCount++
        if (accumulatedPx > stopAfterPx) return accumulatedPx
    }
    if (markdownSiblingsElided(blocks)) {
        if (drawnCount > 0) accumulatedPx = accumulatedPx.saturatingAdd(budget.metrics.blockSpacingPx)
        accumulatedPx = accumulatedPx.saturatingAdd(budget.metrics.bodyLargeLinePx)
    }
    return accumulatedPx
}

/** Strict pixel lower bound for a list block, short-circuiting past [stopAfterPx]. */
private fun listBlockMinHeightPx(
    block: MarkdownBlockFfi.ListBlock,
    depth: Int,
    budget: MarkdownCollapseBudget,
    stopAfterPx: Int,
): Int {
    val metrics = budget.metrics
    val visibleItems = markdownVisibleSiblings(block.items)
    val itemSpacingPx = if (block.tight) metrics.tightListSpacingPx else metrics.blockSpacingPx
    var accumulatedPx = 0
    for (index in visibleItems.indices) {
        if (index > 0) accumulatedPx = accumulatedPx.saturatingAdd(itemSpacingPx)
        val remaining = (stopAfterPx - accumulatedPx).coerceAtLeast(0)
        val itemBodyPx =
            blockListMinHeightPx(visibleItems[index].blocks, EMPTY_BLANK_LINES, depth + 1, budget, remaining)
        accumulatedPx = accumulatedPx.saturatingAdd(maxOf(metrics.bodyLargeLinePx, itemBodyPx))
        if (accumulatedPx > stopAfterPx) return accumulatedPx
    }
    if (markdownSiblingsElided(block.items)) {
        if (visibleItems.isNotEmpty()) accumulatedPx = accumulatedPx.saturatingAdd(itemSpacingPx)
        accumulatedPx = accumulatedPx.saturatingAdd(metrics.bodyLargeLinePx)
    }
    return accumulatedPx
}

/** Strict pixel lower bound for a [MarkdownBlockFfi.Table], matching [MarkdownTableLayout] geometry. */
private fun tableMinHeightPx(
    block: MarkdownBlockFfi.Table,
    metrics: MarkdownCollapseMetrics,
): Int {
    val visible = markdownVisibleTable(block.header, block.rows)
    val totalRows = 1 + visible.rows.size
    var nonEmptyRows = if (visible.header.cells.isNotEmpty() || visible.header.cellsElided) 1 else 0
    for (row in visible.rows) {
        if (row.cells.isNotEmpty() || row.cellsElided) nonEmptyRows++
    }
    val dividers = (totalRows - 1).coerceAtLeast(0)
    val itemCount = totalRows + dividers + if (visible.rowsElided) 1 else 0
    val markerHeight = if (visible.rowsElided) metrics.bodyLargeLinePx else 0
    val spacing = (itemCount - 1).coerceAtLeast(0).saturatingMul(metrics.tableRowSpacingPx)
    return nonEmptyRows
        .saturatingMul(metrics.bodyMediumLinePx)
        .saturatingAdd(dividers.saturatingMul(metrics.dividerHeightPx))
        .saturatingAdd(markerHeight)
        .saturatingAdd(spacing)
}

/**
 * Strict lower bound on rendered text lines for [inlines], capped at [maxLines].
 * When [representedEventIds] is non-empty, elided references may remove adjacent breaks, so the
 * lower bound stays at one line.
 */
private fun inlineMinLineCount(
    inlines: List<MarkdownInlineFfi>,
    representedEventIds: Set<String>,
    maxLines: Int,
): Int {
    if (representedEventIds.isNotEmpty() || maxLines <= 1) return 1
    var lines = 1
    for (inline in markdownVisibleSiblings(inlines)) {
        when (inline) {
            MarkdownInlineFfi.SoftBreak, MarkdownInlineFfi.HardBreak -> lines++
            is MarkdownInlineFfi.Text -> lines = lines.saturatingAdd(inline.content.count { it == '\n' })
            else -> Unit
        }
        if (lines >= maxLines) {
            lines = maxLines
            break
        }
    }
    return lines
}

/** Floor-rounded pixel lower bound for one text line of [style]. */
internal fun Density.minLineHeightPx(style: TextStyle): Int {
    val rawPx =
        when {
            style.lineHeight.isSp -> style.lineHeight.toPx()
            style.lineHeight.isEm && style.fontSize.isSp -> style.fontSize.toPx() * style.lineHeight.value
            style.fontSize.isSp -> style.fontSize.toPx()
            else -> 0f
        }
    return floor(rawPx).toInt().coerceAtLeast(0)
}

/** Saturating addition bounded below [Int.MAX_VALUE] so hostile inputs cannot overflow. */
internal fun Int.saturatingAdd(other: Int): Int {
    val sum = this.toLong() + other.toLong()
    return sum.coerceIn(0L, MAX_SATURATED_HEIGHT_PX.toLong()).toInt()
}

/** Saturating multiplication bounded below [Int.MAX_VALUE] so hostile inputs cannot overflow. */
internal fun Int.saturatingMul(other: Int): Int {
    val product = this.toLong() * other.toLong()
    return product.coerceIn(0L, MAX_SATURATED_HEIGHT_PX.toLong()).toInt()
}
