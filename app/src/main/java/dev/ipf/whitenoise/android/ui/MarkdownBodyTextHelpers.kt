package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import dev.ipf.whitenoise.android.ui.conversation.messages.ForwardTextActionsToMessageRow
import dev.ipf.whitenoise.android.ui.conversation.messages.MAX_ROW_CUSTOM_ACTIONS
import dev.ipf.whitenoise.android.ui.conversation.messages.messageSearchHighlight
import dev.ipf.whitenoise.android.ui.conversation.messages.messageSearchMatchRanges
import dev.ipf.whitenoise.android.ui.conversation.messages.ttsReadAloudHighlight

internal class MarkdownTextLayoutTracker {
    var layoutResult: TextLayoutResult? = null
    var coordinates: LayoutCoordinates? = null
    var needsHighlight: Boolean = false
}

/**
 * Returns true only when [next] changes geometry, line metrics, or layout inputs relative to [previous], avoiding
 * recomposition loops caused by reference-unequal `MultiParagraph` instances on unchanged redraws while still
 * refreshing active highlights if async font resolution shifts glyph bounds on any line.
 */
internal fun textLayoutGeometryChanged(
    previous: TextLayoutResult?,
    next: TextLayoutResult,
): Boolean =
    previous == null ||
        previous.size != next.size ||
        previous.lineCount != next.lineCount ||
        previous.firstBaseline != next.firstBaseline ||
        previous.lastBaseline != next.lastBaseline ||
        previous.layoutInput != next.layoutInput ||
        (0 until next.lineCount).any { line ->
            previous.getLineLeft(line) != next.getLineLeft(line) ||
                previous.getLineRight(line) != next.getLineRight(line) ||
                previous.getLineTop(line) != next.getLineTop(line) ||
                previous.getLineBottom(line) != next.getLineBottom(line)
        }

internal data class MarkdownLeafLinks(
    val destinations: List<String>,
    val hasAnnotations: Boolean,
)

/** Extracts actionable link destinations and annotation presence in a single span scan. */
internal fun markdownLeafLinks(text: AnnotatedString): MarkdownLeafLinks {
    val annotations = text.getLinkAnnotations(0, text.length)
    if (annotations.isEmpty()) return MarkdownLeafLinks(emptyList(), hasAnnotations = false)
    val destinations = annotations.mapNotNull { range -> markdownLinkDestination(range.item) }.distinct()
    return MarkdownLeafLinks(destinations, hasAnnotations = true)
}

/**
 * Builds TTS and search highlight modifiers for one Markdown leaf without writing snapshot state
 * while neither highlight is active, while reading the already-measured layout immediately on
 * stationary-list activation (#4419).
 */
@Composable
internal fun rememberMarkdownBodyTextHighlightModifier(
    leafId: String,
    leafText: String,
    tracker: MarkdownTextLayoutTracker,
    readHighlightLayoutVersion: () -> Int,
): Modifier {
    val highlight = rememberTtsLeafHighlight(leafId, leafText)
    val searchHighlight = LocalMessageSearchHighlight.current
    val searchRanges =
        remember(searchHighlight?.needle, leafText) {
            searchHighlight?.let { messageSearchMatchRanges(leafText, it.needle) }.orEmpty()
        }
    val hasSearchHighlight = searchHighlight != null && searchRanges.isNotEmpty()
    val needsHighlight = highlight != null || hasSearchHighlight
    tracker.needsHighlight = needsHighlight
    if (!needsHighlight) return Modifier
    val layout = tracker.layoutResult.takeIf { readHighlightLayoutVersion() >= 0 }
    var modifier: Modifier = Modifier
    if (highlight != null) {
        val highlightStyle = LocalTtsReadAloudHighlightStyle.current ?: rememberMarkdownFallbackHighlightStyle()
        // Its own layer keeps each spoken word from redrawing the rest of a long document (#5955).
        modifier = modifier.graphicsLayer().ttsReadAloudHighlight(layout, highlight, highlightStyle)
    }
    if (hasSearchHighlight) {
        modifier = modifier.messageSearchHighlight(layout, searchRanges, searchHighlight)
    }
    return modifier
}

/**
 * Forwards TTS and copy-link accessibility actions for one Markdown leaf, skipping semantics and
 * row-action effects altogether when a leaf has neither.
 */
@Composable
internal fun rememberMarkdownBodyTextAccessibilityModifier(
    leafId: String,
    leafText: String,
    linkDestinations: List<String>,
    copyLabel: String,
): Modifier {
    val onCopyLink = LocalMarkdownLinkCopyHandler.current
    val speech = ttsSentenceLeafAndRowActions(leafId, leafText, LocalTtsSentenceActions.current)
    val linkActions =
        if (onCopyLink == null || linkDestinations.isEmpty()) {
            emptyList()
        } else {
            linkDestinations.zip(markdownCopyLinkLabels(copyLabel, linkDestinations)) { destination, label ->
                CustomAccessibilityAction(label) {
                    onCopyLink(destination)
                    true
                }
            }
        }
    val leafActions =
        if (speech.own.isEmpty() && linkActions.isEmpty()) {
            emptyList()
        } else {
            (speech.own + linkActions).distinctBy(CustomAccessibilityAction::label).take(MAX_ROW_CUSTOM_ACTIONS)
        }
    val rowActions = if (speech.row.isEmpty() && linkActions.isEmpty()) emptyList() else speech.row + linkActions
    if (rowActions.isNotEmpty()) {
        ForwardTextActionsToMessageRow(rowActions, markdownRowActionKeys(speech.row, linkDestinations, linkActions))
    }
    return leafActionsModifier(leafActions)
}

/**
 * Exposes [actions] when there are any. Not composable, because Compose keeps a lambda written inside a branch as a
 * group, which every leaf would swap when its actions arrive (#5955).
 */
private fun leafActionsModifier(actions: List<CustomAccessibilityAction>): Modifier =
    if (actions.isEmpty()) Modifier else Modifier.semantics { customActions = actions }

/** Each layout consumer keeps its own lifetime; link-free leaves avoid allocating disposal effects. */
@Composable
internal fun rememberMarkdownLayoutDisposal(
    leafId: String,
    text: AnnotatedString,
    reporter: SelectableTextLayoutReporter?,
    linkReporter: MarkdownLinkTextLayoutReporter?,
    reportsLinks: Boolean,
    sentenceReporter: TtsSentenceLayoutReporter?,
) {
    if (reporter != null) {
        DisposableEffect(reporter, leafId, text) { onDispose { reporter(leafId, null, null) } }
    }
    if (linkReporter != null && reportsLinks) {
        DisposableEffect(linkReporter, leafId, text) { onDispose { linkReporter(leafId, text, null, null) } }
    }
    if (sentenceReporter != null) {
        DisposableEffect(sentenceReporter, leafId, text) {
            onDispose { sentenceReporter(leafId, text.text, null, null) }
        }
    }
}

private const val COPY_LINK_KEY_PREFIX = "copy-link:"

/** Builds stable deduplication keys for forwarded row accessibility actions. */
private fun markdownRowActionKeys(
    readAloud: List<CustomAccessibilityAction>,
    destinations: List<String>,
    linkActions: List<CustomAccessibilityAction>,
): List<String> =
    readAloud.map(CustomAccessibilityAction::label) +
        destinations.take(linkActions.size).map { "$COPY_LINK_KEY_PREFIX$it" }
