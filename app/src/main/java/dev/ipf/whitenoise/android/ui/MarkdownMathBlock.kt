@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.boundedIntrinsicWidth
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCopier
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.Radii

internal const val MARKDOWN_MATH_TYPESET_TAG = "markdown-math-typeset"
internal const val MARKDOWN_MATH_COPY_TAG = "markdown-math-copy"
internal const val MARKDOWN_MATH_CELL_TAG = "markdown-math-cell"

/** Lets chunked reader surfaces force raw source fallback when the original unsplit math block was ineligible. */
internal val LocalAllowDisplayMathTypesetting = staticCompositionLocalOf { true }

private const val DECORATIVE_BG_ALPHA = 0.08f
private val COPY_ICON_SIZE = 18.dp
private val COPY_BUTTON_SIZE = 48.dp

/** Discrete Material 3 typography tiers for nested display-math expressions. */
private enum class MathTextTier {
    Large,
    Normal,
    Fraction,
    Script,
}

@Composable
private fun mathTierStyle(
    tier: MathTextTier,
    color: Color,
): TextStyle {
    val base =
        when (tier) {
            MathTextTier.Large -> MaterialTheme.typography.headlineSmall
            MathTextTier.Normal -> MaterialTheme.typography.bodyLarge
            MathTextTier.Fraction -> MaterialTheme.typography.bodyMedium
            MathTextTier.Script -> MaterialTheme.typography.labelSmall
        }
    return base.copy(fontFamily = FontFamily.Serif, color = color)
}

/**
 * Renders a display-math block offline using bounded pure-Compose typesetting when supported,
 * and falls back cleanly to the sanitized TeX source code block on unsupported, malformed,
 * oversized, or plain-text expressions (#5164).
 */
@Composable
internal fun MarkdownMathBlockView(
    content: String,
    useDecorativeBackground: Boolean,
    leafId: String,
    fallback: @Composable () -> Unit,
) {
    val allowTypesetting = LocalAllowDisplayMathTypesetting.current
    val sanitized = remember(content) { markdownSafeDisplayText(content, Int.MAX_VALUE).trimEnd('\n') }
    val parsed = remember(sanitized, allowTypesetting) { if (allowTypesetting) parseDisplayMath(sanitized) else null }
    if (parsed == null || !parsed.hasTypesetStructure) {
        fallback()
        return
    }
    val scrollState = rememberSaveable(sanitized, leafId, saver = ScrollState.Saver) { ScrollState(0) }
    val clipboard = rememberClipboardCopier()
    val copyLabel = stringResource(R.string.markdown_math_copy_source)
    val formulaDescription = stringResource(R.string.markdown_math_accessibility_format, parsed.accessibleText)
    val contentColor = LocalContentColor.current
    val backgroundColor =
        if (useDecorativeBackground) contentColor.copy(alpha = DECORATIVE_BG_ALPHA) else Color.Transparent
    val shape = RoundedCornerShape(Radii.sm)

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .background(backgroundColor, shape)
                    .clip(shape)
                    .padding(
                        end = Dimens.spaceXs,
                        top = Dimens.spaceSm,
                        bottom = Dimens.spaceSm,
                    ).testTag(MARKDOWN_MATH_TYPESET_TAG),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        .semantics(mergeDescendants = true) { contentDescription = formulaDescription }
                        .codeOverflowFade(scrollState)
                        .horizontalScroll(scrollState, enabled = scrollState.maxValue > 0)
                        .padding(start = Dimens.spaceMd),
                contentAlignment = Alignment.Center,
            ) {
                MathDocumentLayout(document = parsed, contentColor = contentColor)
            }
            IconButton(
                onClick = { clipboard.copy(sanitized, copyLabel) },
                modifier = Modifier.size(COPY_BUTTON_SIZE).testTag(MARKDOWN_MATH_COPY_TAG),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_content_copy),
                    contentDescription = copyLabel,
                    tint = contentColor.copy(alpha = 0.72f),
                    modifier = Modifier.size(COPY_ICON_SIZE),
                )
            }
        }
    }
}

@Composable
private fun MathDocumentLayout(
    document: DisplayMathDocument,
    contentColor: Color,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
    ) {
        if (document.casesBrace) {
            Text(text = "{", style = mathTierStyle(MathTextTier.Large, contentColor))
        }
        if (document.lines.any { it.cells.size > 1 }) {
            MathAlignedGrid(document = document, contentColor = contentColor)
        } else {
            Column(
                horizontalAlignment = if (document.casesBrace) Alignment.Start else Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Dimens.spaceSm),
            ) {
                document.lines.forEach { line ->
                    MathNodeSequence(
                        nodes = line.cells.firstOrNull().orEmpty(),
                        tier = MathTextTier.Normal,
                        color = contentColor,
                    )
                }
            }
        }
    }
}

private data class IndexedMathCell(
    val row: Int,
    val col: Int,
    val nodes: List<MathNode>,
)

@Composable
private fun MathAlignedGrid(
    document: DisplayMathDocument,
    contentColor: Color,
) {
    val rowCount = document.lines.size
    val columnCount = document.lines.maxOf { it.cells.size }
    val cells =
        remember(document) {
            document.lines.flatMapIndexed { row, line ->
                line.cells.mapIndexedNotNull { col, cell ->
                    if (cell.isNotEmpty()) IndexedMathCell(row, col, cell) else null
                }
            }
        }
    val columnGapPx = with(LocalDensity.current) { Dimens.spaceSm.roundToPx() }
    val rowGapPx = with(LocalDensity.current) { Dimens.spaceSm.roundToPx() }
    Layout(
        content = {
            cells.forEach { cell ->
                MathNodeSequence(
                    nodes = cell.nodes,
                    tier = MathTextTier.Normal,
                    color = contentColor,
                    modifier = Modifier.testTag(MARKDOWN_MATH_CELL_TAG),
                )
            }
        },
    ) { measurables, constraints ->
        val cellConstraints = Constraints(0, Constraints.Infinity, 0, Constraints.Infinity)
        val placeables = measurables.map { it.measure(cellConstraints) }
        val colWidths = IntArray(columnCount)
        val rowHeights = IntArray(rowCount)
        cells.forEachIndexed { index, cell ->
            colWidths[cell.col] = maxOf(colWidths[cell.col], placeables[index].width)
            rowHeights[cell.row] = maxOf(rowHeights[cell.row], placeables[index].height)
        }
        val (colStarts, totalWidth) = mathGridOffsets(colWidths, columnGapPx)
        val (rowStarts, totalHeight) = mathGridOffsets(rowHeights, rowGapPx)
        layout(
            width = totalWidth.coerceIn(constraints.minWidth, constraints.maxWidth),
            height = totalHeight.coerceIn(constraints.minHeight, constraints.maxHeight),
        ) {
            cells.forEachIndexed { index, cell ->
                val p = placeables[index]
                val alignRight = !document.casesBrace && cell.col % 2 == 0
                val cellX =
                    if (alignRight) {
                        colStarts[cell.col] + (colWidths[cell.col] - p.width)
                    } else {
                        colStarts[cell.col]
                    }
                p.placeRelative(cellX, rowStarts[cell.row] + (rowHeights[cell.row] - p.height) / 2)
            }
        }
    }
}

private fun mathGridOffsets(
    sizes: IntArray,
    gapPx: Int,
): Pair<IntArray, Int> {
    val starts = IntArray(sizes.size)
    var offset = 0
    for (index in sizes.indices) {
        starts[index] = offset
        offset += sizes[index] + gapPx
    }
    return starts to (offset - gapPx).coerceAtLeast(0)
}

@Composable
private fun MathNodeSequence(
    nodes: List<MathNode>,
    tier: MathTextTier,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        nodes.forEach { node ->
            MathNodeView(node = node, tier = tier, color = color)
        }
    }
}

@Composable
private fun MathNodeView(
    node: MathNode,
    tier: MathTextTier,
    color: Color,
) {
    val style = mathTierStyle(tier, color)
    when (node) {
        is MathNode.Text ->
            Text(
                text = node.text,
                style =
                    style.copy(
                        fontStyle = if (node.italic) FontStyle.Italic else FontStyle.Normal,
                        fontWeight = if (node.bold) FontWeight.Bold else FontWeight.Normal,
                    ),
                softWrap = false,
            )
        is MathNode.Operator ->
            Text(
                text = node.text,
                style = if (node.large) mathTierStyle(MathTextTier.Large, color) else style,
                softWrap = false,
                modifier = Modifier.padding(horizontal = 2.dp),
            )
        is MathNode.Fraction -> MathFractionView(node, tier, color)
        is MathNode.Root -> MathRootView(node, tier, color)
        is MathNode.Script -> MathScriptView(node, tier, color)
        is MathNode.Delimited -> MathDelimitedView(node, tier, color)
    }
}

@Composable
private fun MathFractionView(
    fraction: MathNode.Fraction,
    tier: MathTextTier,
    color: Color,
) {
    val childTier = if (tier == MathTextTier.Normal) MathTextTier.Fraction else MathTextTier.Script
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.boundedIntrinsicWidth(IntrinsicSize.Max).padding(horizontal = 4.dp),
    ) {
        Box(modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)) {
            MathNodeSequence(fraction.numerator, childTier, color)
        }
        Spacer(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(color),
        )
        Box(modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)) {
            MathNodeSequence(fraction.denominator, childTier, color)
        }
    }
}

@Composable
private fun MathRootView(
    root: MathNode.Root,
    tier: MathTextTier,
    color: Color,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(horizontal = 2.dp),
    ) {
        root.index?.let { indexNodes ->
            Box(modifier = Modifier.padding(bottom = 8.dp)) {
                MathNodeSequence(indexNodes, MathTextTier.Script, color)
            }
        }
        Text(text = "√", style = mathTierStyle(tier, color), softWrap = false)
        Box(
            modifier =
                Modifier
                    .drawBehind {
                        val stroke = 1.dp.toPx()
                        drawLine(
                            color = color,
                            start = Offset(0f, stroke / 2f),
                            end = Offset(size.width, stroke / 2f),
                            strokeWidth = stroke,
                        )
                    }.padding(start = 2.dp, end = 3.dp, top = 2.dp),
        ) {
            MathNodeSequence(root.radicand, tier, color)
        }
    }
}

@Composable
private fun MathScriptView(
    script: MathNode.Script,
    tier: MathTextTier,
    color: Color,
) {
    val stackedLimits = script.base is MathNode.Operator && script.base.large
    if (stackedLimits) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 2.dp),
        ) {
            script.superscript?.let { MathNodeSequence(it, MathTextTier.Script, color) }
            MathNodeView(script.base, tier, color)
            script.subscript?.let { MathNodeSequence(it, MathTextTier.Script, color) }
        }
    } else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            MathNodeView(script.base, tier, color)
            Column(
                horizontalAlignment = Alignment.Start,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                script.superscript?.let {
                    Box(modifier = Modifier.padding(bottom = if (script.subscript == null) 6.dp else 0.dp)) {
                        MathNodeSequence(it, MathTextTier.Script, color)
                    }
                }
                script.subscript?.let {
                    Box(modifier = Modifier.padding(top = if (script.superscript == null) 6.dp else 0.dp)) {
                        MathNodeSequence(it, MathTextTier.Script, color)
                    }
                }
            }
        }
    }
}

@Composable
private fun MathDelimitedView(
    delimited: MathNode.Delimited,
    tier: MathTextTier,
    color: Color,
) {
    val delimStyle = mathTierStyle(tier, color)
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (delimited.open.isNotEmpty()) Text(delimited.open, style = delimStyle, softWrap = false)
        MathNodeSequence(delimited.body, tier, color)
        if (delimited.close.isNotEmpty()) Text(delimited.close, style = delimStyle, softWrap = false)
    }
}
