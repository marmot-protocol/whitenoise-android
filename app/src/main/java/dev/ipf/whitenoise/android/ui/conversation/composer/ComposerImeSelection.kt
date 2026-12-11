package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.core.MentionComposer
import kotlin.math.abs

/** Lets the field distinguish a keyboard range proposal from touch, caret and accessibility changes. */
internal class ComposerImeSelection(
    val readAcceptedValue: () -> TextFieldValue,
) {
    private var dispatchedSelection: TextRange? = null
    private var lastCollapsedText: String? = null
    private var lastCollapsedChip: IntRange? = null
    private var lastCollapsedRequested: Int? = null
    private var lastCollapsedProjected: Int? = null
    private var lastCollapsedStaleDrag: Boolean = false

    /** Exposes the keyboard's range only while Compose consumes the command or drains its batch. */
    fun dispatch(
        selection: TextRange?,
        command: () -> Boolean,
    ): Boolean {
        val previous = dispatchedSelection
        dispatchedSelection = selection
        return try {
            command()
        } finally {
            dispatchedSelection = previous
        }
    }

    /**
     * Keeps mentions atomic during keyboard selection and cursor moves: expands a backward or forward
     * keyboard range across a mention as soon as its moving edge enters one (including direct crossings
     * across a stationary anchor), and steps a collapsed keyboard caret cleanly across mentions without
     * oscillating on consecutive absolute cursor drag updates.
     */
    fun project(
        proposed: TextFieldValue,
        highlightMentionChips: Boolean,
    ): TextFieldValue {
        val requested = dispatchedSelection?.takeIf { highlightMentionChips }
        val current = readAcceptedValue()
        val selection = proposed.selection
        val selectionOnly = proposed.text == current.text && current.composition == null && proposed.composition == null
        val canProject =
            requested != null &&
                selectionOnly &&
                matchesBoundedRequest(requested, selection, proposed.text.length)
        if (!canProject) {
            clearCollapsedCaretHistory()
            return proposed
        }

        val projected =
            if (selection.collapsed) {
                stepCollapsedKeyboardCaret(proposed.text, current.selection, selection)
            } else {
                clearCollapsedCaretHistory()
                expandKeyboardRange(proposed.text, current.selection, selection)
            }
        return if (projected == selection) proposed else proposed.copy(selection = projected)
    }

    private fun matchesBoundedRequest(
        requested: TextRange,
        selection: TextRange,
        textLength: Int,
    ): Boolean {
        val bounded =
            TextRange(
                requested.start.coerceIn(0, textLength),
                requested.end.coerceIn(0, textLength),
            )
        return bounded.min == selection.min && bounded.max == selection.max
    }

    private fun clearCollapsedCaretHistory() {
        lastCollapsedText = null
        lastCollapsedChip = null
        lastCollapsedRequested = null
        lastCollapsedProjected = null
        lastCollapsedStaleDrag = false
    }

    /**
     * Steps a collapsed keyboard caret cleanly across a mention chip.
     *
     * Two IME cursor-drag models exist: resynced IMEs emit the next offset relative to the projected
     * chip edge (`current.min`), while stale-absolute IMEs emit successive offsets inside the chip
     * relative to their previous request (`priorRequested`). On the second interior update we classify
     * proximity to `priorRequested` vs `current.min` (giving immediate resynced-edge reversals precedence
     * over an indistinguishable single-frame jump across the whole chip) and then latch stale-absolute
     * tracking for the rest of the drag across that chip so skipped offsets stay monotonic.
     */
    private fun stepCollapsedKeyboardCaret(
        text: String,
        current: TextRange,
        proposed: TextRange,
    ): TextRange {
        val offset = proposed.min
        val chip =
            if (current.collapsed) {
                MentionComposer.chipRanges(text).firstOrNull { offset > it.first && offset <= it.last }
            } else {
                null
            }
        if (chip == null) {
            clearCollapsedCaretHistory()
            return proposed
        }
        val priorRequested = matchingCollapsedRequest(text, chip, current.min)
        val continuingFromPriorRequest =
            isContinuingStaleDrag(priorRequested, offset, current.min)
        val reference = if (continuingFromPriorRequest && priorRequested != null) priorRequested else current.min
        val projected = projectCollapsedCaret(chip, current.min, proposed, reference, continuingFromPriorRequest)
        lastCollapsedText = text
        lastCollapsedChip = chip
        lastCollapsedRequested = offset
        lastCollapsedProjected = projected.min
        lastCollapsedStaleDrag = continuingFromPriorRequest
        return projected
    }

    private fun isContinuingStaleDrag(
        priorRequested: Int?,
        offset: Int,
        currentMin: Int,
    ): Boolean {
        if (priorRequested == null) return false
        val jumpedToProjectedEdge =
            abs(offset - currentMin) == 1 && abs(offset - priorRequested) > MAX_STALE_DRAG_SKIP
        val nearPrior = lastCollapsedStaleDrag || abs(offset - priorRequested) <= abs(offset - currentMin)
        return !jumpedToProjectedEdge && nearPrior
    }

    private fun matchingCollapsedRequest(
        text: String,
        chip: IntRange,
        currentMin: Int,
    ): Int? {
        val matchesTarget = lastCollapsedText == text && lastCollapsedChip == chip
        return lastCollapsedRequested?.takeIf { matchesTarget && lastCollapsedProjected == currentMin }
    }

    private fun projectCollapsedCaret(
        chip: IntRange,
        currentMin: Int,
        proposed: TextRange,
        reference: Int,
        continuingFromPriorRequest: Boolean,
    ): TextRange {
        val offset = proposed.min
        return when {
            continuingFromPriorRequest && offset == reference -> TextRange(currentMin)
            offset < reference -> TextRange(chip.first)
            offset > reference -> TextRange(chip.last + 1)
            else -> proposed
        }
    }

    private fun expandKeyboardRange(
        text: String,
        current: TextRange,
        proposed: TextRange,
    ): TextRange {
        val backward = proposed.max == current.max || proposed.max == current.min
        val forward = proposed.min == current.min || proposed.min == current.max
        if (!backward && !forward) return proposed
        val ranges = MentionComposer.chipRanges(text)
        val expanded =
            (if (backward) expandBackwardMentionRange(ranges, current, proposed) else null)
                ?: (if (forward) expandForwardMentionRange(ranges, current, proposed) else null)
        return expanded ?: proposed
    }
}

private fun expandBackwardMentionRange(
    ranges: List<IntRange>,
    current: TextRange,
    proposed: TextRange,
): TextRange? {
    val chip =
        ranges.firstOrNull {
            it.first < proposed.min && proposed.min <= it.last && it.last < proposed.max
        } ?: return null
    val retreatingOut =
        proposed.max == current.max && current.min == chip.first && proposed.min > current.min
    val boundary = if (retreatingOut) chip.last + 1 else chip.first
    return if (proposed.reversed) TextRange(proposed.max, boundary) else TextRange(boundary, proposed.max)
}

private fun expandForwardMentionRange(
    ranges: List<IntRange>,
    current: TextRange,
    proposed: TextRange,
): TextRange? {
    val chip =
        ranges.firstOrNull {
            proposed.min <= it.first && it.first < proposed.max && proposed.max <= it.last
        } ?: return null
    val chipEnd = chip.last + 1
    val retreatingOut =
        proposed.min == current.min && current.max == chipEnd && proposed.max < current.max
    val boundary = if (retreatingOut) chip.first else chipEnd
    return if (proposed.reversed) TextRange(boundary, proposed.min) else TextRange(proposed.min, boundary)
}

private const val MAX_STALE_DRAG_SKIP = 4

/** Shares one keyboard-selection context across the platform session and its field callback. */
@Composable
internal fun rememberComposerImeSelection(readAcceptedValue: () -> TextFieldValue): ComposerImeSelection {
    val latest = rememberUpdatedState(readAcceptedValue)
    return remember { ComposerImeSelection { latest.value() } }
}
