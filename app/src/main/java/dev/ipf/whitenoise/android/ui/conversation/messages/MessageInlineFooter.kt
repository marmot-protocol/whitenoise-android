@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.LastBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.MessageStatus

/** Bottom-end edited, timestamp, and outgoing-status chrome. The time is laid out in [timeDirection]. */
@Composable
internal fun MessageInlineFooter(
    timeText: String,
    color: Color,
    showStatus: Boolean,
    status: MessageStatus,
    editedLabel: String?,
    onEditedClick: ((Rect?) -> Unit)?,
    showTime: Boolean = true,
    modifier: Modifier = Modifier,
    statusContainerColor: Color? = null,
    allowWrap: Boolean = true,
    timeDirection: TextDirection = TextDirection.Unspecified,
) {
    val baselineIndex = footerBaselineIndex(showTime, editedLabel != null, showStatus)
    Layout(
        modifier = modifier,
        content = {
            MessageInlineFooterItems(
                timeText = timeText,
                color = color,
                showStatus = showStatus,
                status = status,
                editedLabel = editedLabel,
                onEditedClick = onEditedClick,
                showTime = showTime,
                statusContainerColor = statusContainerColor,
                timeDirection = timeDirection,
            )
        },
    ) { measurables, constraints ->
        val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        val gap = FooterItemSpacing.roundToPx()
        val rows =
            if (allowWrap || placeables.isEmpty()) {
                footerItemRows(placeables.map { it.width }, constraints.maxWidth, gap)
            } else {
                listOf(placeables.indices.toList())
            }
        val rowWidths = rows.map { indices -> indices.sumOf { placeables[it].width } + gap * (indices.size - 1) }
        val rowHeights = rows.map { indices -> indices.maxOf { placeables[it].height } }
        val width = (rowWidths.maxOrNull() ?: 0).coerceIn(constraints.minWidth, constraints.maxWidth)
        val height = rowHeights.sum().coerceIn(constraints.minHeight, constraints.maxHeight)
        val alignmentLines = footerAlignmentLines(placeables, rows, rowHeights, baselineIndex)
        layout(width, height, alignmentLines) {
            var y = 0
            rows.forEachIndexed { rowIndex, indices ->
                var x = if (allowWrap) width - rowWidths[rowIndex] else 0
                indices.forEach { index ->
                    val placeable = placeables[index]
                    placeable.placeRelative(x, y + (rowHeights[rowIndex] - placeable.height) / 2)
                    x += placeable.width + gap
                }
                y += rowHeights[rowIndex]
            }
        }
    }
}

/** Partition bounded metadata from the timestamp backwards, preserving reading order within rows. */
internal fun footerItemRows(
    widths: List<Int>,
    maxWidth: Int,
    gap: Int,
): List<List<Int>> {
    val rows = mutableListOf<List<Int>>()
    var row = mutableListOf<Int>()
    var rowWidth = 0
    widths.indices.reversed().forEach { index ->
        val required = widths[index] + if (row.isEmpty()) 0 else gap
        if (row.isNotEmpty() && rowWidth + required > maxWidth) {
            rows.add(0, row)
            row = mutableListOf()
            rowWidth = 0
        }
        row.add(0, index)
        rowWidth += widths[index] + if (row.size == 1) 0 else gap
    }
    if (row.isNotEmpty()) rows.add(0, row)
    return rows
}

private fun footerAlignmentLines(
    placeables: List<Placeable>,
    rows: List<List<Int>>,
    rowHeights: List<Int>,
    baselineIndex: Int?,
): Map<AlignmentLine, Int> {
    val baselinePlaceable = baselineIndex?.let(placeables::get)
    val baselineRow = rows.indexOfFirst { baselineIndex != null && baselineIndex in it }
    val baselineY =
        if (baselineRow >= 0 && baselinePlaceable != null) {
            rowHeights.take(baselineRow).sum() + (rowHeights[baselineRow] - baselinePlaceable.height) / 2
        } else {
            null
        }
    val baseline =
        baselinePlaceable?.get(LastBaseline)?.takeIf { it != AlignmentLine.Unspecified }
            ?: baselinePlaceable?.get(FirstBaseline)
            ?: AlignmentLine.Unspecified
    return if (baseline == AlignmentLine.Unspecified || baselineY == null) {
        emptyMap()
    } else {
        val firstRowBaseline =
            rows.first().firstNotNullOfOrNull { index ->
                val itemBaseline = placeables[index][FirstBaseline]
                itemBaseline.takeIf { it != AlignmentLine.Unspecified }?.let {
                    (rowHeights.first() - placeables[index].height) / 2 + it
                }
            } ?: (baselineY + baseline)
        mapOf<AlignmentLine, Int>(
            FirstBaseline to firstRowBaseline,
            LastBaseline to baselineY + baseline,
        )
    }
}

/**
 * Footer items in prototype order: the edited label, outgoing delivery glyph, and timestamp.
 */
@Suppress("FunctionNaming")
@Composable
private fun MessageInlineFooterItems(
    timeText: String,
    color: Color,
    showStatus: Boolean,
    status: MessageStatus,
    editedLabel: String?,
    onEditedClick: ((Rect?) -> Unit)?,
    showTime: Boolean,
    statusContainerColor: Color?,
    timeDirection: TextDirection,
) {
    editedLabel?.let {
        Text(
            text = it,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            modifier = Modifier.editedLabelTarget(it, onEditedClick),
        )
    }
    if (showStatus) {
        OutgoingMessageStatusIcon(status, tint = color, containerColor = statusContainerColor)
    }
    if (showTime) {
        val style = MaterialTheme.typography.labelSmall.copy(textDirection = timeDirection)
        Text(timeText, style = style, color = color)
    }
}

/** The time carries the baseline; it follows the edited label and delivery glyph. */
private fun footerBaselineIndex(
    showTime: Boolean,
    hasEditedLabel: Boolean,
    showStatus: Boolean,
): Int? =
    when {
        showTime -> (if (hasEditedLabel) 1 else 0) + (if (showStatus) 1 else 0)
        hasEditedLabel -> 0
        else -> null
    }

private val FooterItemSpacing = 3.dp
