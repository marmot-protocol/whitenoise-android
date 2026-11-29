@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Returns the smallest scroll offset that exposes the current selection. A
 * selection that fits is kept wholly visible; a selection taller than the
 * viewport follows its active edge instead of jumping to the end of the
 * draft. Returning the current offset is intentional when no motion is
 * needed, which keeps bulk IME commits from fighting the timeline re-anchor.
 */
internal fun composerCaretScrollTarget(
    currentScroll: Int,
    viewportHeight: Int,
    maxScroll: Int,
    selection: ComposerSelectionLayout,
): Int {
    if (viewportHeight <= 0 || maxScroll <= 0) return currentScroll.coerceIn(0, maxScroll.coerceAtLeast(0))

    val viewportTop = currentScroll.toFloat()
    val viewportBottom = viewportTop + viewportHeight
    val selectionHeight = (selection.bottom - selection.top).coerceAtLeast(0f)
    val desired =
        if (selectionHeight <= viewportHeight) {
            when {
                selection.top < viewportTop -> floor(selection.top).toInt()
                selection.bottom > viewportBottom -> ceil(selection.bottom - viewportHeight).toInt()
                else -> currentScroll
            }
        } else {
            when {
                selection.activeCaretTop < viewportTop -> floor(selection.activeCaretTop).toInt()
                selection.activeCaretBottom > viewportBottom ->
                    ceil(selection.activeCaretBottom - viewportHeight).toInt()
                else -> currentScroll
            }
        }
    return desired.coerceIn(0, maxScroll)
}

internal data class ComposerSelectionLayout(
    val top: Float,
    val bottom: Float,
    val activeCaretTop: Float,
    val activeCaretBottom: Float,
)

internal data class ComposerTextLayoutSnapshot(
    val sourceText: String,
    val transformedText: TransformedText,
    val result: TextLayoutResult,
)

/** Maps the original selection into the current transformed text layout. */
private fun composerSelectionLayout(
    layout: TextLayoutResult,
    value: TextFieldValue,
    transformedText: TransformedText,
): ComposerSelectionLayout {
    /** Returns a cursor rectangle after clamping and transforming the original offset. */
    fun cursorRect(originalOffset: Int) =
        layout.getCursorRect(
            transformedText.offsetMapping
                .originalToTransformed(originalOffset.coerceIn(0, value.text.length))
                .coerceIn(0, transformedText.text.length),
        )

    val start = cursorRect(value.selection.start)
    val active = cursorRect(value.selection.end)
    return ComposerSelectionLayout(
        top = minOf(start.top, active.top),
        bottom = maxOf(start.bottom, active.bottom),
        activeCaretTop = active.top,
        activeCaretBottom = active.bottom,
    )
}

/** Applies the smallest scroll correction needed to expose [selection]. */
private suspend fun ScrollState.keepComposerSelectionVisible(selection: ComposerSelectionLayout) {
    val target =
        composerCaretScrollTarget(
            currentScroll = value,
            viewportHeight = viewportSize,
            maxScroll = maxValue,
            selection = selection,
        )
    if (target != value) scrollTo(target)
}

/**
 * Reanchors the scroll before the measured editor is placed. The ordinary
 * effect remains the fallback for a layout result delivered after measure,
 * while this path prevents a newly pasted end caret from being painted off
 * screen for the first frame of a composer resize.
 */
internal fun Modifier.keepComposerSelectionVisibleDuringLayout(
    scrollState: ScrollState,
    correctionGate: ComposerLayoutCaretCorrectionGate,
    anchoredGrowth: () -> Boolean,
    selectionLayout: () -> ComposerSelectionLayout?,
): Modifier =
    layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        if (anchoredGrowth()) {
            // The draft fits its destination height: hold the first line still while the row
            // reveals the next one, instead of scrolling the caret line into a one-line viewport.
            if (scrollState.value != 0) scrollState.dispatchRawDelta(-scrollState.value.toFloat())
        } else {
            selectionLayout()?.let { selection ->
                val target =
                    composerCaretScrollTarget(
                        currentScroll = scrollState.value,
                        viewportHeight = scrollState.viewportSize,
                        maxScroll = scrollState.maxValue,
                        selection = selection,
                    )
                val delta = target - scrollState.value
                // One measure-time dispatch per distinct correction: this pass
                // reads geometry that can be one frame stale, so re-dispatching the
                // same correction against the settled effect-time value ping-pongs
                // the scroll forever and Compose never goes idle. The ordinary
                // effect owns steady-state convergence.
                val correct =
                    delta != 0 &&
                        correctionGate.shouldCorrect(selection, scrollState.viewportSize, scrollState.maxValue)
                if (correct) {
                    scrollState.dispatchRawDelta(delta.toFloat())
                }
            }
        }
        layout(placeable.width, placeable.height) {
            placeable.placeRelative(0, 0)
        }
    }

/** The selection geometry in this layout, or null until the field has laid out exactly [value] and [transformed]. */
internal fun ComposerTextLayoutSnapshot.selectionLayoutFor(
    value: TextFieldValue,
    transformed: TransformedText,
): ComposerSelectionLayout? =
    takeIf { sourceText == value.text && transformedText == transformed }
        ?.let { composerSelectionLayout(layout = result, value = value, transformedText = transformedText) }

/** Everything one caret-follow pass depends on. An equal request is not run again, as with effect keys. */
private data class ComposerCaretFollowRequest(
    val selection: ComposerSelectionLayout?,
    val viewportHeight: Int,
    val maxScroll: Int,
    val suspended: Boolean,
    val anchoredGrowth: Boolean,
)

/**
 * Scrolls the editor to keep the selection visible after the field lays out. The selection and scroll geometry are
 * read by a snapshot flow, not by composition, so a text layout callback does not recompose its caller again.
 * A changed request cancels the previous scroll, like a restarted effect.
 */
@Composable
internal fun ComposerCaretFollowEffect(
    scrollState: ScrollState,
    selection: () -> ComposerSelectionLayout?,
    suspended: () -> Boolean,
    anchoredGrowth: () -> Boolean,
) {
    val latestSelection by rememberUpdatedState(selection)
    val latestSuspended by rememberUpdatedState(suspended)
    val latestAnchoredGrowth by rememberUpdatedState(anchoredGrowth)
    LaunchedEffect(scrollState) {
        snapshotFlow {
            ComposerCaretFollowRequest(
                selection = latestSelection(),
                viewportHeight = scrollState.viewportSize,
                maxScroll = scrollState.maxValue,
                suspended = latestSuspended(),
                anchoredGrowth = latestAnchoredGrowth(),
            )
        }.collectLatest { request ->
            if (!request.suspended && !request.anchoredGrowth) {
                request.selection?.let { scrollState.keepComposerSelectionVisible(it) }
            }
        }
    }
}
