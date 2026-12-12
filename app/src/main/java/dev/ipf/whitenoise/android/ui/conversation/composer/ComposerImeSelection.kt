package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.core.MentionComposer
import kotlin.math.abs

/**
 * Lets the field distinguish a keyboard range proposal from touch, caret and accessibility changes.
 *
 * Keeps mentions atomic across keyboard caret drags, forward selections, and retreating ranges while preserving
 * backward keyboard ranges that enter `@npub1…` during glide-delete: rewriting Gboard's requested selection emits a
 * mismatched `updateSelection` that makes Gboard reset its input context and abort deletion on release (#5047).
 */
internal class ComposerImeSelection(
    val readAcceptedValue: () -> TextFieldValue,
) {
    private var dispatchedSelection: TextRange? = null
    private var preservedSelection: TextRange? = null
    internal var pendingClipboardExpansion: Pair<String, String>? = null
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

    /** Delivers [proposed] after keyboard mention stepping, forward snapping, or backward range preservation. */
    fun applyValueChange(
        proposed: TextFieldValue,
        highlightMentionChips: Boolean,
        deliver: (TextFieldValue) -> Unit,
    ) {
        val current = readAcceptedValue()
        val selection = proposed.selection
        if (!canProjectKeyboardSelection(proposed, current, highlightMentionChips)) {
            clearCollapsedCaretHistory()
            val keepPendingClipboard =
                preservedSelection != null && (proposed.text != current.text || proposed.selection.collapsed)
            if (!keepPendingClipboard) pendingClipboardExpansion = null
            preservedSelection = null
            deliver(proposed)
        } else if (selection.collapsed) {
            preservedSelection = null
            pendingClipboardExpansion = null
            val projected = stepCollapsedKeyboardCaret(proposed.text, current.selection, selection)
            deliver(if (projected == selection) proposed else proposed.copy(selection = projected))
        } else {
            clearCollapsedCaretHistory()
            val decision = classifyKeyboardRange(proposed.text, current.selection, selection)
            preservedSelection = if (decision.preserve) selection else null
            pendingClipboardExpansion =
                if (decision.preserve) preservedMentionClipboardPair(proposed, selection) else null
            if (decision.preserve) {
                withPreservedChipSelection(selection) { deliver(proposed) }
            } else {
                val projected = decision.projected
                deliver(if (projected == selection) proposed else proposed.copy(selection = projected))
            }
        }
    }

    /** Returns the preserved backward keyboard chip range while it still matches the accepted editor selection. */
    fun preservedChipSelection(): TextRange? = preservedSelection?.takeIf { it == readAcceptedValue().selection }

    private fun canProjectKeyboardSelection(
        proposed: TextFieldValue,
        current: TextFieldValue,
        highlightMentionChips: Boolean,
    ): Boolean {
        val requested = dispatchedSelection?.takeIf { highlightMentionChips } ?: return false
        val selectionOnly = proposed.text == current.text && current.composition == null && proposed.composition == null
        val bounded =
            TextRange(
                requested.start.coerceIn(0, proposed.text.length),
                requested.end.coerceIn(0, proposed.text.length),
            )
        val matchesBounded = bounded.min == proposed.selection.min && bounded.max == proposed.selection.max
        return selectionOnly && matchesBounded
    }

    private fun clearCollapsedCaretHistory() {
        lastCollapsedText = null
        lastCollapsedChip = null
        lastCollapsedRequested = null
        lastCollapsedProjected = null
        lastCollapsedStaleDrag = false
    }

    /**
     * Steps a collapsed keyboard caret cleanly across a mention chip across both resynced and stale-absolute IME
     * cursor-drag models without oscillating on consecutive absolute updates.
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
        val matchesTarget = lastCollapsedText == text && lastCollapsedChip == chip
        val priorRequested = lastCollapsedRequested?.takeIf { matchesTarget && lastCollapsedProjected == current.min }
        val continuingFromPriorRequest = isContinuingStaleDrag(priorRequested, offset, current.min)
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

    internal companion object {
        private var activePreservedSelection: TextRange? = null

        internal fun isPreserving(selection: TextRange): Boolean = activePreservedSelection == selection

        private inline fun withPreservedChipSelection(
            selection: TextRange,
            block: () -> Unit,
        ) {
            val previous = activePreservedSelection
            activePreservedSelection = selection
            try {
                block()
            } finally {
                activePreservedSelection = previous
            }
        }
    }
}

private const val MAX_STALE_DRAG_SKIP = 4

/** Shares one keyboard-selection context across the platform session and its field callback. */
@Composable
internal fun rememberComposerImeSelection(readAcceptedValue: () -> TextFieldValue): ComposerImeSelection {
    val latest = rememberUpdatedState(readAcceptedValue)
    return remember { ComposerImeSelection { latest.value() } }
}
