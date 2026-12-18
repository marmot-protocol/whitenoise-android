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
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlin.math.abs

internal const val COMPOSER_SLOT_MOTION_MILLIS = 200
private const val COMPOSER_SLOT_ENTRANCE_SCALE = 0.6f

/** The projected hole reports final geometry while its neighbours are still moving. */
internal object ComposerLiftedSlot

/**
 * Where slot [index] of [count] packed slots sits in a group [columns] wide. Rows stack from the bottom up so
 * primary actions stay anchored beside Send while overflow actions rise cleanly onto upper rows; each row starts at
 * the group's start, or ends at its end when [endAligned], so a hidden slot never leaves a hole.
 */
internal fun composerSlotCell(
    index: Int,
    count: Int,
    columns: Int,
    endAligned: Boolean,
): Pair<Int, Int> {
    val perRow = columns.coerceAtLeast(1)
    val rows = if (count <= 0) 1 else (count + perRow - 1) / perRow
    val rowFromBottom = index / perRow
    val row = rows - 1 - rowFromBottom
    val column = index % perRow
    val inRow = minOf(perRow, count - rowFromBottom * perRow)
    return row to if (endAligned) perRow - inRow + column else column
}

/** One slot's drawn position: [target] is its packed place, [offset] the position it glides through. */
private class ComposerSlotPosition(
    var target: IntOffset,
) {
    val offset = Animatable(target, IntOffset.VectorConverter)
    var gliding = false
}

/** The drawn position of every keyed slot, and the last arranged slot topology. */
private class ComposerSlotPlacements(
    private val scope: CoroutineScope,
) {
    private val slots = mutableMapOf<Any, ComposerSlotPosition>()
    private var keys: List<Any> = emptyList()
    private var lastColumns: Int = 0
    private var lastPitch: Int = 0

    /**
     * Begins a placement pass; true when the set/order of shown slots, column count, or adaptive pitch changed
     * since the last pass. Pure outer container resizes that leave the topology intact snap immediately.
     */
    fun begin(
        next: List<Any>,
        columns: Int,
        pitch: Int,
    ): Boolean {
        if (next == keys && columns == lastColumns && pitch == lastPitch) return false
        val changed = keys.isNotEmpty()
        slots.keys.retainAll(next.toSet())
        keys = next
        lastColumns = columns
        lastPitch = pitch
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
 * Packs equal-pitch toolbar slots, keyed by their layout IDs, into bottom-anchored rows [columns] wide; unbounded
 * width keeps one scrollable row. The layout spans only the shown rows (plus any row still being vacated by an active
 * glide) and aligns them to the bottom edge so hidden reserved rows never lift visible actions into mid-air and
 * gliding icons are never clipped mid-flight. With [motion], slots glide smoothly when actions enter, leave, reorder,
 * or adapt pitch.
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
        // Aligns the packed columns to the group's horizontal edge and keeps shown rows anchored to the bottom.
        val inset = if (endAligned) (width - perRow * pitch).coerceAtLeast(0) else 0
        val glide = placements.begin(ids, perRow, pitch) && motion
        val positions =
            placeables.indices.map { index ->
                val (row, column) = composerSlotCell(index, placeables.size, perRow, endAligned)
                val targetX = inset + column * pitch
                // Track vertical coordinates relative to the bottom edge so growing from 1 to 2 rows inside
                // a bottom-aligned container never causes stationary bottom-row actions to jump upward.
                val bottomRelativeTarget = IntOffset(targetX, (rows - 1 - row).coerceAtLeast(0) * rowHeight)
                if (motion && ids[index] !== ComposerLiftedSlot) {
                    placements.position(ids[index], bottomRelativeTarget, glide)
                } else {
                    placements.snap(ids[index], bottomRelativeTarget)
                    bottomRelativeTarget
                }
            }
        val moving = positions.indices.filter { placements.moving(ids[it]) }
        val glidingBottom = moving.maxOfOrNull { positions[it].y + placeables[it].height } ?: 0
        val icon = ComposerShortcutIconSize.roundToPx()
        val height = constraints.constrainHeight(maxOf(rows * rowHeight, glidingBottom))
        val bottomRowY = (height - rowHeight).coerceAtLeast(0)
        layout(width, height) {
            placeables.forEachIndexed { index, placeable ->
                val animated = positions[index]
                val drawn = IntOffset(animated.x, bottomRowY - animated.y)
                val z = if (index in moving) (positions.size - index).toFloat() else 0f
                val opacity =
                    if (ids[index] === ComposerLiftedSlot) {
                        1f
                    } else {
                        composerSlotOpacity(index, positions, moving, pitch, icon)
                    }
                placeSlot(placeable, drawn, z, opacity)
            }
        }
    }
}

/** Fully obscured controls cannot intercept taps intended for the visible glyph. */
private fun Placeable.PlacementScope.placeSlot(
    slot: Placeable,
    drawn: IntOffset,
    z: Float,
    opacity: Float,
) {
    if (opacity == 1f) {
        slot.placeRelative(drawn, zIndex = z)
    } else if (opacity > 0f) {
        slot.placeRelativeWithLayer(drawn.x, drawn.y, zIndex = z) { alpha = opacity }
    }
}

/**
 * Give gliding icons priority over a new neighbour and break ties in display order, just like hit testing.
 * The lower icon fades through the gap between slots and stays hidden while the two glyphs would intersect.
 */
internal fun composerSlotOpacity(
    index: Int,
    positions: List<IntOffset>,
    moving: List<Int>,
    pitch: Int,
    icon: Int,
): Float {
    var gap = pitch
    for (other in moving) {
        if (other == index) break
        val delta = positions[index] - positions[other]
        gap = minOf(gap, maxOf(abs(delta.x), abs(delta.y)))
    }
    return if (gap >= pitch) 1f else (gap - icon).coerceAtLeast(0).toFloat() / (pitch - icon).coerceAtLeast(1)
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
