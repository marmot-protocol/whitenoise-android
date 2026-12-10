@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

internal const val COMPOSER_SLOT_MOTION_MILLIS = 200
private const val COMPOSER_SLOT_ENTRANCE_SCALE = 0.6f

/**
 * Where slot [index] of [count] packed slots sits in a group [columns] wide. Rows fill in order; each row
 * starts at the group's start, or ends at its end when [endAligned], so a hidden slot never leaves a hole.
 */
internal fun composerSlotCell(
    index: Int,
    count: Int,
    columns: Int,
    endAligned: Boolean,
): Pair<Int, Int> {
    val perRow = columns.coerceAtLeast(1)
    val row = index / perRow
    val column = index % perRow
    val inRow = minOf(perRow, count - row * perRow)
    return row to if (endAligned) perRow - inRow + column else column
}

/** One slot's drawn position: [target] is its packed place, [offset] the position it glides through. */
private class ComposerSlotPosition(
    var target: IntOffset,
) {
    val offset = Animatable(target, IntOffset.VectorConverter)
    var gliding = false
}

/** The drawn position of every keyed slot, and the slot keys of the last placement. */
private class ComposerSlotPlacements(
    private val scope: CoroutineScope,
) {
    private val slots = mutableMapOf<Any, ComposerSlotPosition>()
    private var keys: List<Any> = emptyList()

    /** Begins a placement pass; true when the set or order of shown slots changed since the last one. */
    fun begin(next: List<Any>): Boolean {
        if (next == keys) return false
        val changed = keys.isNotEmpty()
        slots.keys.retainAll(next.toSet())
        keys = next
        return changed
    }

    /**
     * Where to draw [key], packed at [target]. A changed arrangement glides from the drawn position; any other
     * change, such as the composer resizing, moves the slot at once so it never lags behind the surface.
     */
    fun position(
        key: Any,
        target: IntOffset,
        glide: Boolean,
    ): IntOffset {
        val slot = slots.getOrPut(key) { ComposerSlotPosition(target) }
        if (slot.target != target) {
            slot.target = target
            slot.gliding = glide
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                if (glide) {
                    slot.offset.animateTo(target, tween(COMPOSER_SLOT_MOTION_MILLIS, easing = FastOutSlowInEasing))
                } else {
                    slot.offset.snapTo(target)
                }
            }
        }
        // Until the glide starts, its offset still holds the previous position, so the slot never flashes ahead.
        return if (slot.gliding) slot.offset.value else target
    }

    /** Moves [key] to [target] without starting a glide when motion is disabled. */
    fun snap(
        key: Any,
        target: IntOffset,
    ) {
        val slot = slots[key] ?: return
        if (slot.target != target || slot.gliding) {
            slot.target = target
            slot.gliding = false
            scope.launch(start = CoroutineStart.UNDISPATCHED) { slot.offset.snapTo(target) }
        }
    }

    /** Whether [key] is still gliding; it then draws and takes touches above a slot entering beneath it. */
    fun moving(key: Any): Boolean = slots[key]?.let { it.gliding && it.offset.value != it.target } == true
}

/**
 * Packs equal-pitch toolbar slots, keyed by their layout IDs, into rows [columns] wide; unbounded width keeps one
 * scrollable row. The layout spans only the shown rows (plus any row still being vacated by an active glide), so a
 * scrolling parent never scrolls to an emptied row and upward-gliding icons are never clipped mid-flight. With
 * [motion], slots glide to their new places when a slot appears, leaves or moves.
 */
@Composable
internal fun ComposerToolbarSlotLayout(
    columns: Int,
    endAligned: Boolean,
    motion: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val placements = remember(scope) { ComposerSlotPlacements(scope) }
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        val ids = measurables.mapIndexed { index, measurable -> measurable.layoutId ?: index }
        val pitch = placeables.maxOfOrNull { it.width } ?: 0
        val rowHeight = placeables.maxOfOrNull { it.height } ?: 0
        val perRow = if (constraints.hasBoundedWidth) columns.coerceAtLeast(1) else placeables.size.coerceAtLeast(1)
        val rows = if (placeables.isEmpty()) 0 else (placeables.size + perRow - 1) / perRow
        val width =
            if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.constrainWidth(perRow * pitch)
        // Aligns the packed columns to the group's edge when the group is wider than its columns.
        val inset = if (endAligned) (width - perRow * pitch).coerceAtLeast(0) else 0
        val glide = placements.begin(ids) && motion
        val positions =
            placeables.indices.map { index ->
                val (row, column) = composerSlotCell(index, placeables.size, perRow, endAligned)
                val target = IntOffset(inset + column * pitch, row * rowHeight)
                if (motion) {
                    placements.position(ids[index], target, glide)
                } else {
                    placements.snap(ids[index], target)
                    target
                }
            }
        val glidingBottom =
            if (motion) {
                positions.indices
                    .filter { placements.moving(ids[it]) }
                    .maxOfOrNull { positions[it].y + placeables[it].height }
                    ?: 0
            } else {
                0
            }
        val height = constraints.constrainHeight(maxOf(rows * rowHeight, glidingBottom))
        layout(width, height) {
            placeables.forEachIndexed { index, placeable ->
                val zIndex = if (motion && placements.moving(ids[index])) 1f else 0f
                placeable.placeRelative(positions[index], zIndex = zIndex)
            }
        }
    }
}

/** A slot that joins an already drawn composer grows in from its centre; slots present at first draw do not. */
@Composable
internal fun Modifier.composerSlotEntrance(animate: Boolean): Modifier {
    val progress = remember { Animatable(if (animate) 0f else 1f) }
    LaunchedEffect(progress) {
        if (progress.value < 1f) {
            progress.animateTo(1f, tween(COMPOSER_SLOT_MOTION_MILLIS, easing = FastOutSlowInEasing))
        }
    }
    return graphicsLayer {
        val value = progress.value
        alpha = value
        val scale = COMPOSER_SLOT_ENTRANCE_SCALE + (1f - COMPOSER_SLOT_ENTRANCE_SCALE) * value
        scaleX = scale
        scaleY = scale
    }
}
