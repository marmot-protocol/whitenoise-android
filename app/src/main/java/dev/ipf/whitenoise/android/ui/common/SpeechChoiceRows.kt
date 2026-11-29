package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

/** How far into the first hidden row an overflowing speech list ends: past the edge fade, short of a whole row. */
internal val SpeechChoicePeek = SCROLL_EDGE_FADE_HEIGHT + 8.dp

/**
 * Where the speech choice rows sit in the list's content, by index, as top until bottom in pixels. It drives two
 * rules (#4347): an overflowing list stops part-way through a row, and a selected row below the fold scrolls into
 * view the first time the rows appear.
 */
@Stable
internal class SpeechChoiceRows {
    val bounds = mutableStateMapOf<Int, IntRange>()
    var revealed by mutableStateOf(false)

    /** The bounds of the first [count] rows, or null until every one of them has been placed. */
    fun placed(count: Int): Map<Int, IntRange>? = bounds.filterKeys { it < count }.takeIf { it.size == count }
}

/**
 * The list height that ends [peek] pixels into a row, so an overflowing list shows part of the next choice beyond the
 * edge fade. A cap on a fixed height can end exactly on a row edge and hide the later choices with no cue. [rows] are
 * content-space bounds; a list that fits within [budget], or has no row to cut, keeps [budget].
 */
internal fun choiceListHeightCap(
    rows: Collection<IntRange>,
    budget: Int,
    peek: Int,
): Int {
    // Bounds are `top until bottom`, so a row's bottom is `last + 1`.
    val overflows = (rows.maxOfOrNull { it.last + 1 } ?: 0) > budget
    val cutRow = rows.filter { it.first + peek <= budget && it.last + 1 - it.first > peek }.maxByOrNull { it.first }
    return if (overflows && cutRow != null) cutRow.first + peek else budget
}

/** [revealScrollTarget]'s answer when the selected row needs no scroll. */
internal const val NO_REVEAL_SCROLL = -1

/**
 * Where to scroll so the selected row sits mid-list, [NO_REVEAL_SCROLL] when it is already in full view, or null
 * while the rows or the capped list height are not laid out yet. [placed] holds every row's bounds, [viewport] is
 * the list's current height, and [budget] and [peek] are [choiceListHeightCap]'s inputs.
 */
internal fun revealScrollTarget(
    placed: Map<Int, IntRange>?,
    selectedIndex: Int,
    viewport: Int,
    budget: Int,
    peek: Int,
): Int? {
    val row = placed?.get(selectedIndex)
    return when {
        row == null -> null
        // Until the cap is applied the list still has its uncapped height, which would centre on the wrong viewport.
        // A short dialog can give the list less than the cap, so the row is compared with the actual viewport.
        viewport !in 1..choiceListHeightCap(placed.values, budget, peek) -> null
        row.last < viewport -> NO_REVEAL_SCROLL
        else -> (row.first + row.last) / 2 - viewport / 2
    }
}

/**
 * Scrolls the row at [selectedIndex] into the middle of [scroll]'s viewport once the [count] rows and the capped list
 * height are laid out, when it starts below the fold. It runs once per dialog, so returning from an in-place editor
 * keeps the rows where they were. [budget] and [peek] are pixels, as for [choiceListHeightCap].
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun RevealSelectedRowOnce(
    rows: SpeechChoiceRows,
    count: Int,
    selectedIndex: Int,
    scroll: ScrollState,
    budget: Int,
    peek: Int,
) {
    LaunchedEffect(rows, selectedIndex) {
        if (rows.revealed || selectedIndex < 0) return@LaunchedEffect
        val target =
            snapshotFlow { revealScrollTarget(rows.placed(count), selectedIndex, scroll.viewportSize, budget, peek) }
                .filterNotNull()
                .first()
        rows.revealed = true
        if (target != NO_REVEAL_SCROLL) scroll.scrollTo(target)
    }
}
