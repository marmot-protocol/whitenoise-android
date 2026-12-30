@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * One row of short choices when all fit at their natural width, otherwise a full-width column in the given order. Large
 * text always stacks, however wide the card is. The [content] lists the allowing choices with the primary first, then
 * the last [declining] ones. In the row the declining choices keep the start edge and the allowing ones the end edge
 * with the primary last, so the free space separates refusing from allowing.
 */
@Composable
internal fun AgentCompactChoiceLayout(
    declining: Int,
    content: @Composable () -> Unit,
) {
    val largeText = agentButtonTextIsLarge()
    Layout(content = content, modifier = Modifier.fillMaxWidth()) { measurables, constraints ->
        val gap = CompactGap.roundToPx()
        val natural = measurables.sumOf { it.maxIntrinsicWidth(Constraints.Infinity) }
        val fits = natural + gap * (measurables.size - 1) <= constraints.maxWidth
        if (fits && !largeText) {
            choiceRow(measurables, declining, gap, constraints.maxWidth)
        } else {
            choiceColumn(measurables, WhiteNoiseSpacing.Related.roundToPx(), constraints.maxWidth)
        }
    }
}

/** Whether button text is about 1.5 times its normal size on screen, by Android's font size alone or with the app's. */
@Composable
internal fun agentButtonTextIsLarge(): Boolean {
    val size = MaterialTheme.typography.labelLarge.fontSize
    return with(LocalDensity.current) { size.toDp() } >= LargeButtonText
}

/** All choices on one row: the refusal at the start, the others at the end, primary last. */
private fun MeasureScope.choiceRow(
    measurables: List<Measurable>,
    declining: Int,
    gap: Int,
    width: Int,
): MeasureResult {
    val placeables = measurables.map { it.measure(Constraints(maxWidth = width)) }
    val height = placeables.maxOf { it.height }
    return layout(width, height) {
        var start = 0
        placeables.takeLast(declining).forEach { choice ->
            choice.placeRelative(start, (height - choice.height) / 2)
            start += choice.width + gap
        }
        var end = width
        placeables.dropLast(declining).forEach { choice ->
            choice.placeRelative(end - choice.width, (height - choice.height) / 2)
            end -= choice.width + gap
        }
    }
}

/** Each choice on its own full-width line, for long labels, large text and narrow cards. */
private fun MeasureScope.choiceColumn(
    measurables: List<Measurable>,
    gap: Int,
    width: Int,
): MeasureResult {
    val placeables = measurables.map { it.measure(Constraints(minWidth = width, maxWidth = width)) }
    return layout(width, placeables.sumOf { it.height } + gap * (placeables.size - 1)) {
        var top = 0
        placeables.forEach { choice ->
            choice.placeRelative(0, top)
            top += choice.height + gap
        }
    }
}

/** Between choices of the row, whose buttons keep their own room around the label as well. */
private val CompactGap = 2.dp

/** Normally 14 dp. */
private val LargeButtonText = 20.dp
