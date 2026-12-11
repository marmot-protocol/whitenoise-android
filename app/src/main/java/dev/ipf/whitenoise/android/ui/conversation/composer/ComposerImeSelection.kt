package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.core.MentionComposer

/** Lets the field distinguish a keyboard range proposal from touch, caret and accessibility changes. */
internal class ComposerImeSelection(
    val readAcceptedValue: () -> TextFieldValue,
) {
    private var dispatchedSelection: TextRange? = null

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

    /** Includes the whole mention when the keyboard moves a range's left edge into it. */
    fun project(
        proposed: TextFieldValue,
        highlightMentionChips: Boolean,
    ): TextFieldValue {
        val requested = dispatchedSelection?.takeIf { highlightMentionChips } ?: return proposed
        val current = readAcceptedValue()
        val selection = proposed.selection
        val backwardKeyboardRange =
            !selection.collapsed &&
                requested.min == selection.min &&
                requested.max == selection.max &&
                selection.max == current.selection.max
        val selectionOnly = proposed.text == current.text && current.composition == null && proposed.composition == null
        val chip =
            if (backwardKeyboardRange && selectionOnly) {
                MentionComposer.chipRanges(proposed.text).firstOrNull {
                    it.first < selection.min && selection.min <= it.last && it.last < selection.max
                }
            } else {
                null
            }
        return if (chip == null) {
            proposed
        } else {
            val expanded =
                if (selection.reversed) TextRange(selection.max, chip.first) else TextRange(chip.first, selection.max)
            proposed.copy(selection = expanded)
        }
    }
}

/** Shares one keyboard-selection context across the platform session and its field callback. */
@Composable
internal fun rememberComposerImeSelection(readAcceptedValue: () -> TextFieldValue): ComposerImeSelection {
    val latest = rememberUpdatedState(readAcceptedValue)
    return remember { ComposerImeSelection { latest.value() } }
}
