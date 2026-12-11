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
    private var lastCollapsedRequested: Int? = null
    private var lastCollapsedProjected: Int? = null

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
        if (requested == null) {
            clearCollapsedCaretHistory()
            return proposed
        }
        val current = readAcceptedValue()
        val selection = proposed.selection
        val boundedRequest =
            TextRange(
                requested.start.coerceIn(0, proposed.text.length),
                requested.end.coerceIn(0, proposed.text.length),
            )
        val matchesRequest = boundedRequest.min == selection.min && boundedRequest.max == selection.max
        val selectionOnly = proposed.text == current.text && current.composition == null && proposed.composition == null
        if (!matchesRequest || !selectionOnly) {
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

    private fun clearCollapsedCaretHistory() {
        lastCollapsedText = null
        lastCollapsedRequested = null
        lastCollapsedProjected = null
    }

    private fun stepCollapsedKeyboardCaret(
        text: String,
        current: TextRange,
        proposed: TextRange,
    ): TextRange {
        if (!current.collapsed) {
            clearCollapsedCaretHistory()
            return proposed
        }
        val offset = proposed.min
        val chip = MentionComposer.chipRanges(text).firstOrNull { offset > it.first && offset <= it.last }
        if (chip == null) {
            clearCollapsedCaretHistory()
            return proposed
        }
        val priorRequested = lastCollapsedRequested
        val continuingFromPriorRequest =
            lastCollapsedText == text &&
                lastCollapsedProjected == current.min &&
                priorRequested != null &&
                abs(offset - priorRequested) <= abs(offset - current.min)
        val reference = if (continuingFromPriorRequest) priorRequested else current.min
        val chipEnd = chip.last + 1
        val projected =
            when {
                continuingFromPriorRequest && offset == reference -> TextRange(current.min)
                offset < reference -> TextRange(chip.first)
                offset > reference -> TextRange(chipEnd)
                else -> proposed
            }
        lastCollapsedText = text
        lastCollapsedRequested = offset
        lastCollapsedProjected = projected.min
        return projected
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
        if (backward) {
            val chip =
                ranges.firstOrNull {
                    it.first < proposed.min && proposed.min <= it.last && it.last < proposed.max
                }
            if (chip != null) {
                return if (proposed.reversed) {
                    TextRange(proposed.max, chip.first)
                } else {
                    TextRange(chip.first, proposed.max)
                }
            }
        }
        if (forward) {
            val chip =
                ranges.firstOrNull {
                    proposed.min <= it.first && it.first < proposed.max && proposed.max <= it.last
                }
            if (chip != null) {
                val chipEnd = chip.last + 1
                return if (proposed.reversed) TextRange(chipEnd, proposed.min) else TextRange(proposed.min, chipEnd)
            }
        }
        return proposed
    }
}

/** Shares one keyboard-selection context across the platform session and its field callback. */
@Composable
internal fun rememberComposerImeSelection(readAcceptedValue: () -> TextFieldValue): ComposerImeSelection {
    val latest = rememberUpdatedState(readAcceptedValue)
    return remember { ComposerImeSelection { latest.value() } }
}
