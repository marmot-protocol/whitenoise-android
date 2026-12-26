package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The line count at which the composer adopts its editing layout, mirrored by the pill's hysteresis. */
internal const val COMPOSER_MULTILINE_CONTROL_LINES = 3

/** Drafts up to this many characters are always measured whole; longer ones start from this many. */
internal const val COMPOSER_MEASURED_PREFIX_CHARS = 4_000

/**
 * The draft measured for the composer: the layout its height should target, and the line count that
 * decides which layout it belongs in. The two can disagree, which is the whole point of measuring
 * twice, so they are reported separately — using the destination layout's own count for the decision
 * would let a draft that wraps to three compact lines but two editing lines stay compact while
 * targeting the shorter editing height, clipping the text it had just grown for.
 */
internal data class ComposerDraftMeasurement(
    val layout: TextLayoutResult,
    val crossoverLineCount: Int,
)

/**
 * Whether the draft should be measured at the editing width rather than the compact one: either it is
 * already editing, or its compact wrap has crossed the line count that adopts the editing layout.
 * Kept separate from the measuring so the branch can be asserted without depending on text wrapping.
 */
internal fun composerMeasuresAtEditingWidth(
    startsEditing: Boolean,
    compactLineCount: Int,
    multilineControlsSuppressed: Boolean,
): Boolean =
    startsEditing ||
        (!multilineControlsSuppressed && compactLineCount >= COMPOSER_MULTILINE_CONTROL_LINES)

/**
 * Measures the draft at the width it will settle at, not the one it is leaving.
 *
 * The compact and editing layouts inset the editor differently, and the inset animates between them.
 * Measuring a bulk insert at the compact width produced a tall first target, the extra lines then
 * flipped the layout to editing, the wider inset re-wrapped the text shorter, and the height animation
 * reversed mid-flight — the stepped growth a paste or a dictation commit showed. Measuring once more at
 * the editing width whenever the draft is about to cross into that layout makes the first target final,
 * while [ComposerDraftMeasurement.crossoverLineCount] keeps reporting the compact width's count so the
 * crossover itself is still decided by the layout the draft is actually leaving.
 *
 * Only as much of the draft as fills [enoughHeightPx] is laid out, see [composerBoundedTextLayout].
 */
@Suppress("LongParameterList") // One measurement decision; its inputs belong together.
internal fun composerDestinationTextLayout(
    measurer: TextMeasurer,
    text: AnnotatedString,
    style: TextStyle,
    editingWidthPx: Int,
    compactWidthPx: Int,
    startsEditing: Boolean,
    multilineControlsSuppressed: Boolean,
    enoughHeightPx: Int,
): ComposerDraftMeasurement {
    fun measure(widthPx: Int): TextLayoutResult =
        composerBoundedTextLayout(text, enoughHeightPx) { shown ->
            measurer.measure(text = shown, style = style, constraints = Constraints(maxWidth = widthPx))
        }
    if (startsEditing) {
        // The editor's insets are driven by the same editing state, so a draft that starts editing is
        // already drawn at this width — its own count is the rendered one, and a compact count here
        // would describe a row the reader is not looking at.
        val editing = measure(editingWidthPx)
        return ComposerDraftMeasurement(editing, editing.lineCount)
    }
    val compact = measure(compactWidthPx)
    val crossesIntoEditing =
        composerMeasuresAtEditingWidth(
            startsEditing = false,
            compactLineCount = compact.lineCount,
            multilineControlsSuppressed = multilineControlsSuppressed,
        )
    val layout = if (crossesIntoEditing) measure(editingWidthPx) else compact
    return ComposerDraftMeasurement(layout, compact.lineCount)
}

/**
 * Lays out [text] whole, or only a beginning of it that is already at least [enoughHeightPx] tall.
 *
 * The composer never shows more than the window holds, so a draft past that height sizes it the same
 * however long it is. Laying out all of a 75,000 character draft on every keystroke froze the app until
 * Android offered to close it (#6461).
 */
internal fun composerBoundedTextLayout(
    text: AnnotatedString,
    enoughHeightPx: Int,
    layout: (AnnotatedString) -> TextLayoutResult,
): TextLayoutResult {
    var length = COMPOSER_MEASURED_PREFIX_CHARS
    while (length < text.length) {
        val beginning = layout(text.subSequence(0, length))
        val tallEnough = beginning.size.height >= enoughHeightPx
        if (tallEnough && beginning.lineCount >= COMPOSER_MULTILINE_CONTROL_LINES) return beginning
        length *= 2
    }
    return layout(text)
}

/** Remembers the draft's [composerDestinationTextLayout], measured up to the height of the window. */
@Composable
@Suppress("LongParameterList") // One measurement decision; its inputs belong together.
internal fun rememberComposerDraftMeasurement(
    text: AnnotatedString,
    style: TextStyle,
    editingWidth: Dp,
    compactWidth: Dp,
    startsEditing: Boolean,
    multilineControlsSuppressed: Boolean,
): ComposerDraftMeasurement {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val windowHeightPx = LocalWindowInfo.current.containerSize.height
    val editingWidthPx = with(density) { editingWidth.coerceAtLeast(1.dp).roundToPx() }
    val compactWidthPx = with(density) { compactWidth.coerceAtLeast(1.dp).roundToPx() }
    return remember(
        text,
        style,
        editingWidthPx,
        compactWidthPx,
        startsEditing,
        multilineControlsSuppressed,
        windowHeightPx,
        measurer,
    ) {
        composerDestinationTextLayout(
            measurer = measurer,
            text = text,
            style = style,
            editingWidthPx = editingWidthPx,
            compactWidthPx = compactWidthPx,
            startsEditing = startsEditing,
            multilineControlsSuppressed = multilineControlsSuppressed,
            enoughHeightPx = windowHeightPx,
        )
    }
}
