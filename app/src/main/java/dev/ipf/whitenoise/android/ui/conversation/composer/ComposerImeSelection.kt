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
        val canProject =
            requested != null &&
                matchesBoundedRequest(requested, selection, proposed.text.length) &&
                isSelectionOnly(current, proposed)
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

    private fun isSelectionOnly(
        current: TextFieldValue,
        proposed: TextFieldValue,
    ): Boolean = proposed.text == current.text && current.composition == null && proposed.composition == null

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
        val chip = collapsedMentionChip(text, current, offset)
        if (chip == null) {
            clearCollapsedCaretHistory()
            return proposed
        }
        val priorRequested = matchingCollapsedRequest(text, chip, current.min)
        val continuingFromPriorRequest =
            priorRequested != null &&
                (lastCollapsedStaleDrag || abs(offset - priorRequested) <= abs(offset - current.min))
        val reference = if (continuingFromPriorRequest && priorRequested != null) priorRequested else current.min
        val projected = projectCollapsedCaret(chip, current.min, proposed, reference, continuingFromPriorRequest)
        lastCollapsedText = text
        lastCollapsedChip = chip
        lastCollapsedRequested = offset
        lastCollapsedProjected = projected.min
        lastCollapsedStaleDrag = continuingFromPriorRequest
        return projected
    }

    private fun collapsedMentionChip(
        text: String,
        current: TextRange,
        offset: Int,
    ): IntRange? =
        if (current.collapsed) {
            MentionComposer.chipRanges(text).firstOrNull { offset > it.first && offset <= it.last }
        } else {
            null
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
            (if (backward) expandBackwardRange(ranges, proposed) else null)
                ?: (if (forward) expandForwardRange(ranges, proposed) else null)
        return expanded ?: proposed
    }

    private fun expandBackwardRange(
        ranges: List<IntRange>,
        proposed: TextRange,
    ): TextRange? {
        val chip =
            ranges.firstOrNull {
                it.first < proposed.min && proposed.min <= it.last && it.last < proposed.max
            } ?: return null
        return if (proposed.reversed) TextRange(proposed.max, chip.first) else TextRange(chip.first, proposed.max)
    }

    private fun expandForwardRange(
        ranges: List<IntRange>,
        proposed: TextRange,
    ): TextRange? {
        val chip =
            ranges.firstOrNull {
                proposed.min <= it.first && it.first < proposed.max && proposed.max <= it.last
            } ?: return null
        val chipEnd = chip.last + 1
        return if (proposed.reversed) TextRange(chipEnd, proposed.min) else TextRange(proposed.min, chipEnd)
    }
}

/** Shares one keyboard-selection context across the platform session and its field callback. */
@Composable
internal fun rememberComposerImeSelection(readAcceptedValue: () -> TextFieldValue): ComposerImeSelection {
    val latest = rememberUpdatedState(readAcceptedValue)
    return remember { ComposerImeSelection { latest.value() } }
}
