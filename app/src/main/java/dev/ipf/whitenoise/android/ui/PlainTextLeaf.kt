package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.core.ProfileSanitizer

/** One rendered part of a plain text. [endsLine] when a newline follows it, which no part shows. */
internal data class PlainTextLeaf(
    val leafId: String,
    val text: String,
    val endsLine: Boolean = false,
)

/**
 * What this part shows within [budget] code points, and the budget left for the parts after it. A part that did not
 * fit leaves none, even where the cut came early to keep a flag whole, so what follows it is never read after a gap.
 */
internal fun PlainTextLeaf.visibleWithin(budget: Int): Pair<String, Int> {
    val whole = markdownSafeDisplayText(text, Int.MAX_VALUE)
    val visible = ProfileSanitizer.safeTake(whole, budget)
    if (visible.length < whole.length) return visible to 0
    val newline = if (endsLine) 1 else 0
    return visible to budget - visible.codePointCount(0, visible.length) - newline
}
