package dev.ipf.whitenoise.android.ui.common

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlin.math.roundToInt

private const val SPEECH_PAGE_SLIDE_DIVISOR = 4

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

/** Smoothly swaps between the choice rows and an optional in-place editor while retaining scroll state. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun PopupSurfaceMotion.SpeechChoiceDialogBody(
    choices: List<SpeechChoice>,
    editor: SpeechChoiceEditor?,
    choicesScroll: ScrollState,
    rows: SpeechChoiceRows,
    budget: Int,
    peek: Int,
    listHeight: Dp,
) {
    var retainedEditor by remember { mutableStateOf(editor) }
    if (editor != null) retainedEditor = editor
    val motion = rememberSystemAnimationsEnabled()
    AnimatedContent(
        targetState = editor != null,
        transitionSpec = { speechChoicePageTransition(motion, forward = targetState) },
        label = "speech-choice-body",
    ) { showingEditor ->
        if (showingEditor) {
            (editor ?: retainedEditor)?.content?.invoke(this@SpeechChoiceDialogBody)
        } else {
            val selectedIndex = choices.indexOfFirst { it.selected }
            RevealSelectedRowOnce(rows, choices.size, selectedIndex, choicesScroll, budget, peek)
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = listHeight)
                    .fadingVerticalScroll(choicesScroll)
                    .selectableGroup()
                    .testTag("speech.choice.list"),
            ) {
                choices.forEachIndexed { index, choice ->
                    // The box's parent is the list content, so its position is the row's place in the list.
                    Box(
                        Modifier.onPlaced { placed ->
                            val top = placed.positionInParent().y.roundToInt()
                            val bounds = top until top + placed.size.height
                            if (rows.bounds[index] != bounds) rows.bounds[index] = bounds
                        },
                    ) {
                        WhiteNoiseDialogChoiceRow(
                            title = choice.title,
                            selected = choice.selected,
                            onClick = { if (choice.keepOpen) choice.onClick() else close(choice.onClick) },
                            modifier = Modifier.testTag("speech.choice.$index"),
                            subtitle = choice.subtitle,
                            enabled = choice.enabled && acceptsInput,
                            accessibilityLabel = choice.accessibilityLabel,
                        )
                    }
                }
            }
        }
    }
}

private fun AnimatedContentTransitionScope<*>.speechChoicePageTransition(
    motion: Boolean,
    forward: Boolean,
): ContentTransform =
    if (!motion) {
        (EnterTransition.None togetherWith ExitTransition.None)
            .using(SizeTransform(clip = true) { _, _ -> snap() })
    } else {
        val sign = if (forward) 1 else -1
        val enter =
            slideInHorizontally(SurfaceMotion.Open.spec()) { width -> sign * width / SPEECH_PAGE_SLIDE_DIVISOR } +
                fadeIn(SurfaceMotion.Open.spec())
        val exit =
            slideOutHorizontally(SurfaceMotion.Close.spec()) { width -> -sign * width / SPEECH_PAGE_SLIDE_DIVISOR } +
                fadeOut(SurfaceMotion.Close.spec())
        (enter togetherWith exit).using(SizeTransform(clip = true) { _, _ -> SurfaceMotion.Open.spec() })
    }
