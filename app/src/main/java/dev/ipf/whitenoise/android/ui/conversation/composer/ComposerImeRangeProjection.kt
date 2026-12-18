package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.text.TextRange
import dev.ipf.whitenoise.android.core.MentionComposer

internal data class ComposerImeRangeProjection(
    val projected: TextRange,
    val preserve: Boolean = false,
)

/**
 * Classifies a non-collapsed keyboard range against mention chips: backward entries into a chip preserve the exact IME
 * range for visual-only highlighting (#5047), while retreating backward ranges and forward entries snap to chip edges.
 */
internal fun classifyKeyboardRange(
    text: String,
    current: TextRange,
    proposed: TextRange,
): ComposerImeRangeProjection {
    val backward = proposed.max == current.max || proposed.max == current.min
    val forward = proposed.min == current.min || proposed.min == current.max
    if (!backward && !forward) return ComposerImeRangeProjection(proposed)
    val ranges = MentionComposer.chipRanges(text)
    val forwardProjected = if (forward) expandForwardMentionRange(ranges, current, proposed) else null
    return (if (backward) classifyBackwardMentionRange(ranges, current, proposed) else null)
        ?: ComposerImeRangeProjection(forwardProjected ?: proposed)
}

private fun classifyBackwardMentionRange(
    ranges: List<IntRange>,
    current: TextRange,
    proposed: TextRange,
): ComposerImeRangeProjection? {
    val chip =
        ranges.firstOrNull {
            it.first < proposed.min && proposed.min <= it.last && it.last < proposed.max
        } ?: return null
    val retreatingOut =
        proposed.max == current.max && current.min == chip.first && proposed.min > current.min
    return if (!retreatingOut) {
        ComposerImeRangeProjection(proposed, preserve = true)
    } else {
        val boundary = chip.last + 1
        val released =
            if (proposed.reversed) TextRange(proposed.max, boundary) else TextRange(boundary, proposed.max)
        ComposerImeRangeProjection(released)
    }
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
