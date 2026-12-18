@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.util.lerp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.APP_MOTION_CLOSE_MILLIS
import dev.ipf.whitenoise.android.ui.common.APP_MOTION_OPEN_MILLIS
import dev.ipf.whitenoise.android.ui.common.Explanation
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.common.withTransitionClock

internal const val FOCUSED_ACTION_DISCLOSURE_TEST_TAG = "focused-action-disclosure"

// Both ends remain on screen. Ease the panel and disclosure into each resting position.
internal val DisclosureResizeEasing = CubicBezierEasing(0.33f, 0f, 0.67f, 1f)

private const val DISCLOSURE_OPEN_ROTATION = 180f

/**
 * One progress value owns the panel edge, disclosure and secondary actions. Reversing mid-flight
 * retraces the same measured slots, even if a row is taller than its neighbours.
 */
@Stable
internal class FocusedActionReveal(
    private val progress: State<Float>,
    private val showingAll: Boolean,
) {
    private val hasSpace by derivedStateOf { progress.value > 0f }
    private val settled by derivedStateOf { progress.value >= 1f }

    val rotation: Float get() = progress.value * DISCLOSURE_OPEN_ROTATION

    /** Keep rows for measurement until fully closed. Only fully open actions accept input or TalkBack. */
    @Composable
    fun Cell(content: @Composable () -> Unit) {
        if (showingAll || hasSpace) {
            Box(Modifier.focusedStackInputGuard(showingAll && settled), propagateMinConstraints = true) { content() }
        }
    }

    /** Measure the stable action columns once per layout and put the disclosure on the moving bottom edge. */
    @Composable
    fun Grid(
        grid: FocusedActionGridColumns,
        firstLevelCount: Int,
        disclosureWidth: Dp?,
        content: @Composable () -> Unit,
    ) {
        Layout(content = content) { measurables, _ ->
            val widths = grid.widths.map { it.roundToPx() }
            val actions = if (disclosureWidth == null) measurables else measurables.dropLast(1)
            val cells =
                actions.mapIndexed { index, cell ->
                    cell.measure(Constraints.fixedWidth(widths[index % widths.size]))
                }
            val rows =
                FocusedActionRows(
                    widths,
                    cells.map { it.height },
                    messageActionColumnGap.roundToPx(),
                    firstLevelCount,
                    grid.disclosurePairs,
                )
            val edge = rows.disclosure(progress.value, disclosureWidth?.roundToPx() ?: 0)
            val button = disclosureWidth?.let { measurables.last().measure(Constraints.fixedWidth(edge.width)) }
            val height = if (button == null) rows.height else edge.top + button.height
            val start = if (layoutDirection == LayoutDirection.Ltr) 0f else 1f
            layout(rows.width, height) {
                cells.forEachIndexed { index, cell ->
                    val slot = rows.position(index)
                    val amount = rows.revealed(index, edge)
                    if (amount >= 1f) {
                        cell.placeRelative(slot.x, slot.y)
                    } else if (amount > 0f) {
                        cell.placeRelativeWithLayer(slot.x, slot.y) {
                            clip = true
                            transformOrigin = TransformOrigin(start, 0f)
                            scaleX = amount
                            scaleY = amount
                            alpha = amount
                        }
                    }
                }
                button?.placeRelative(edge.left, edge.top)
            }
        }
    }
}

/** Logical coordinates from the start edge. Compose mirrors placement and the reveal pivot together. */
internal data class FocusedDisclosureFrame(
    val left: Int,
    val top: Int,
    val width: Int,
)

/** Measured row bounds shared by the first level, the expanded menu and every intermediate frame. */
internal class FocusedActionRows(
    private val widths: List<Int>,
    private val heights: List<Int>,
    private val gap: Int,
    private val firstLevelCount: Int,
    private val disclosurePairs: Boolean,
) {
    private val columns = widths.size
    private val tops = heights.chunked(columns).runningFold(0) { top, row -> top + row.max() + gap }
    private val compact = buttonSlot(firstLevelCount)
    private val expanded = buttonSlot(heights.size)
    val width = widths.sum() + gap * (columns - 1)
    val height = (tops.last() - gap).coerceAtLeast(0)

    /** Locate an action or an empty slot immediately after the final row. */
    fun position(index: Int): IntOffset {
        val left = if (index % columns == 0) 0 else widths.first() + gap
        return IntOffset(left, tops[index / columns])
    }

    /** Skip the second column when neither disclosure label fits there. */
    private fun buttonSlot(after: Int): IntOffset {
        val remainder = after % columns
        return position(if (disclosurePairs || remainder == 0) after else after + columns - remainder)
    }

    /** A button leaving a shared row must clear the first-level neighbour before travelling sideways. */
    fun disclosure(
        progress: Float,
        labelWidth: Int,
    ): FocusedDisclosureFrame {
        val top = lerp(compact.y, expanded.y, progress)
        val shiftStart = if (compact.x == 0) compact.y else tops[firstLevelCount / columns + 1]
        val shift = ((top - shiftStart).toFloat() / (expanded.y - shiftStart).coerceAtLeast(1)).coerceIn(0f, 1f)
        val standalone = maxOf(widths.first(), labelWidth).coerceAtMost(width)
        val fromWidth = if (compact.x == 0) standalone else widths.last()
        val toWidth = if (expanded.x == 0) standalone else widths.last()
        return FocusedDisclosureFrame(lerp(compact.x, expanded.x, shift), top, lerp(fromWidth, toWidth, shift))
    }

    /**
     * A partial row scales from its top start corner to stay inside the space above the moving button.
     * Its final neighbour may instead share the row once enough horizontal space opens beside it.
     */
    fun revealed(
        index: Int,
        edge: FocusedDisclosureFrame,
    ): Float {
        if (index < firstLevelCount) return 1f
        val top = tops[index / columns]
        val height = heights[index].coerceAtLeast(1)
        val fraction =
            if (top == expanded.y) {
                val beside = (edge.left - gap).toFloat() / widths.first().coerceAtLeast(1)
                val inside = (edge.top + height - top).toFloat() / height
                minOf(beside, inside)
            } else {
                // An unpaired disclosure can start below a taller cell in the preceding row.
                val start = maxOf(compact.y, top + gap)
                val distance = minOf(height, expanded.y - start).coerceAtLeast(1)
                (edge.top - start).toFloat() / distance
            }
        return fraction.coerceIn(0f, 1f)
    }
}

/** Turn off the transition synchronously when the system disables animations, including mid-flight. */
@Composable
internal fun rememberFocusedActionReveal(showingAll: Boolean): FocusedActionReveal {
    val target = if (showingAll) 1f else 0f
    val progress =
        if (rememberSystemAnimationsEnabled()) {
            val duration = if (showingAll) APP_MOTION_OPEN_MILLIS else APP_MOTION_CLOSE_MILLIS
            val reveal = remember { Animatable(target) }
            LaunchedEffect(target) {
                if (reveal.value != target) {
                    withTransitionClock { reveal.animateTo(target, tween(duration, easing = DisclosureResizeEasing)) }
                }
            }
            reveal.asState()
        } else {
            rememberUpdatedState(target)
        }
    return remember(progress, showingAll) { FocusedActionReveal(progress, showingAll) }
}

/** The row that shows every action, or returns to the first level once they are shown. */
@Composable
internal fun focusedActionDisclosure(
    reveal: FocusedActionReveal,
    showingAll: Boolean,
    onToggle: () -> Unit,
): FocusedMessageAction {
    val label = stringResource(if (showingAll) R.string.fewer_message_actions else R.string.more_message_actions)
    val explanation =
        stringResource(
            if (showingAll) R.string.explanation_message_action_fewer else R.string.explanation_message_action_more,
        )
    return FocusedMessageAction(
        label = label,
        supportingLabel = null,
        enabled = true,
        destructive = false,
        icon = {
            Icon(
                painter = painterResource(R.drawable.ic_expand_more),
                contentDescription = null,
                modifier = Modifier.size(FocusedActionIconSize).graphicsLayer { rotationZ = reveal.rotation },
            )
        },
        onClick = onToggle,
        explanation = Explanation(label, explanation),
        dismissBeforeActivation = false,
    )
}

/**
 * Speaks what activating the disclosure changed. The revealed actions sit before it in reading order, so
 * its state, announced politely as it changes, is how a screen reader learns the full set is showing.
 */
@Composable
internal fun Modifier.focusedActionDisclosureState(showingAll: Boolean): Modifier {
    val state =
        stringResource(if (showingAll) R.string.message_actions_all_shown else R.string.message_actions_common_shown)
    return semantics {
        stateDescription = state
        liveRegion = LiveRegionMode.Polite
    }
}

/**
 * The disclosure under both of its labels, so its width is measured for the longer one and the row
 * keeps one width while its label changes. Empty without a disclosure.
 */
@Composable
internal fun focusedActionDisclosureLabels(disclosure: FocusedMessageAction?): List<FocusedMessageAction> =
    if (disclosure == null) {
        emptyList()
    } else {
        listOf(
            disclosure.copy(label = stringResource(R.string.more_message_actions)),
            disclosure.copy(label = stringResource(R.string.fewer_message_actions)),
        )
    }

/** Back from the full action set: returns to the first level and reports Back handled, or reports it unhandled. */
internal fun MutableState<Boolean>.collapseFullActionSet(): Boolean =
    if (value) {
        value = false
        true
    } else {
        false
    }

/** The action grid's column widths, and whether the disclosure may sit beside an action in the second. */
internal data class FocusedActionGridColumns(
    val widths: List<Dp>,
    val disclosurePairs: Boolean,
)

/**
 * Columns for [actionWidths], the full set's one-line cell widths in menu order, and a disclosure of
 * [disclosureWidth] after the first [firstLevelCount] or after them all (#4077).
 *
 * The first level is a prefix of the full set, so columns sized for the full set hold both states. When
 * either state puts the disclosure beside an action, the second column widens for it if the width allows;
 * otherwise the disclosure starts the next row instead, where it may run past its column.
 */
internal fun focusedActionGridColumns(
    actionWidths: List<Dp>,
    disclosureWidth: Dp?,
    firstLevelCount: Int,
    availableWidth: Dp,
): FocusedActionGridColumns {
    val shared = messageActionColumnWidths(actionWidths, availableWidth)
    val pairedSlot = firstLevelCount % 2 == 1 || actionWidths.size % 2 == 1
    val widths =
        when {
            disclosureWidth == null -> shared
            shared.size == 1 -> listOf(minOf(maxOf(shared.single(), disclosureWidth), availableWidth))
            pairedSlot && shared[0] + messageActionColumnGap + disclosureWidth <= availableWidth ->
                listOf(shared[0], maxOf(shared[1], disclosureWidth))
            else -> shared
        }
    val pairs = disclosureWidth != null && widths.size == 2 && disclosureWidth <= widths[1]
    return FocusedActionGridColumns(widths, disclosurePairs = pairs)
}
