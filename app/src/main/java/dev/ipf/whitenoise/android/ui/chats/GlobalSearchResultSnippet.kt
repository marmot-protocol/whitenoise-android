@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import dev.ipf.whitenoise.android.core.SnippetHighlight
import dev.ipf.whitenoise.android.core.graphemeBoundaryAtOrAfter
import dev.ipf.whitenoise.android.core.graphemeBoundaryAtOrBefore
import dev.ipf.whitenoise.android.ui.EmojiShortcodes
import dev.ipf.whitenoise.android.ui.LocalCustomEmoji
import dev.ipf.whitenoise.android.ui.withSpokenEmojiNames

private const val SNIPPET_LINES = 2

/** The inline emoji boxes a measurement reserves, at their offsets in the measured text. */
private typealias InlineBoxes = List<AnnotatedString.Range<Placeholder>>

/**
 * Keeps a match visible when the text before it leaves no room for it in the normal two-line paragraph. The match
 * gets the second line to itself when the paragraph would hide it, or would end inside a match that fits on one line.
 * The text after such a match is dropped when an ellipsis would not fit beside it. A match too long for one line keeps
 * the paragraph, which shows more of it. The lines are sliced between whole characters, so a match that starts or ends
 * inside one, such as before a combining accent, is shown with all of it while only the match itself stays highlighted.
 * Both layouts give TalkBack the same single text: the whole snippet, with its emoji by name.
 */
@Composable
internal fun GlobalSearchResultSnippet(snippet: SnippetHighlight) {
    val highlight = MaterialTheme.colorScheme.primary
    val content = EmojiShortcodes.content()
    val custom = LocalCustomEmoji.current
    val resources = LocalResources.current
    val text =
        remember(snippet, highlight, custom, resources) {
            EmojiShortcodes.annotate(highlightedSnippet(snippet, highlight)).withSpokenEmojiNames(custom, resources)
        }
    val start = snippet.highlightStart
    if (start <= 0 || start >= snippet.highlightEnd) {
        SearchSnippetLines(text, content, SNIPPET_LINES)
        return
    }

    BoxWithConstraints {
        val measurer = rememberTextMeasurer()
        val style = MaterialTheme.typography.bodyMedium
        val bounds = Constraints(maxWidth = constraints.maxWidth, maxHeight = constraints.maxHeight)
        val placeholders = remember(text, content) { text.inlinePlaceholders(content) }
        val box = placeholders.firstOrNull { start in it.start until it.end }
        val split = box?.start ?: text.text.graphemeBoundaryAtOrBefore(start)
        val matchEnd = text.text.graphemeBoundaryAtOrAfter(snippet.highlightEnd)
        val matchLine = remember(text, split) { text.subSequence(split, text.length) }
        val match = remember(text, split, matchEnd) { text.subSequence(split, matchEnd) }
        val paragraphEnd = measurer.visibleEnd(text, placeholders, style, SNIPPET_LINES, bounds)
        // The second line starts at the match, so it helps a cut match only when the match alone fits it.
        val cutsShortMatch =
            paragraphEnd < matchEnd &&
                measurer.visibleEnd(match, match.inlinePlaceholders(content), style, 1, bounds) >= match.length
        if (paragraphEnd <= start || cutsShortMatch) {
            // An ellipsis can need more room than the match leaves, the text after the match then makes way for it.
            val trimsSuffix =
                cutsShortMatch &&
                    measurer.visibleEnd(matchLine, matchLine.inlinePlaceholders(content), style, 1, bounds) <
                    match.length
            Column(Modifier.clearAndSetSemantics { this.text = text }) {
                SearchSnippetLines(text.subSequence(0, split), content, 1)
                SearchSnippetLines(if (trimsSuffix) match else matchLine, content, 1)
            }
        } else {
            SearchSnippetLines(text, content, SNIPPET_LINES)
        }
    }
}

/** The inline emoji boxes this text reserves, so a measurement matches what the row draws. */
private fun AnnotatedString.inlinePlaceholders(content: Map<String, InlineTextContent>): InlineBoxes =
    getStringAnnotations(EmojiShortcodes.inlineContentTag, 0, length).mapNotNull { range ->
        content[range.item]?.placeholder?.let { AnnotatedString.Range(it, range.start, range.end) }
    }

/** The offset where the drawn text ends once [text] is laid out in [maxLines] ellipsized lines. */
private fun TextMeasurer.visibleEnd(
    text: AnnotatedString,
    placeholders: InlineBoxes,
    style: TextStyle,
    maxLines: Int,
    constraints: Constraints,
): Int {
    val layout =
        measure(
            text = text,
            style = style,
            overflow = TextOverflow.Ellipsis,
            maxLines = maxLines,
            placeholders = placeholders,
            constraints = constraints,
        )
    return layout.getLineEnd(layout.lineCount - 1, visibleEnd = true)
}

/** Draws a snippet paragraph or one of its two reserved lines using the row's regular typography. */
@Composable
private fun SearchSnippetLines(
    text: AnnotatedString,
    content: Map<String, InlineTextContent>,
    maxLines: Int,
) {
    Text(
        text = text,
        inlineContent = content,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}
