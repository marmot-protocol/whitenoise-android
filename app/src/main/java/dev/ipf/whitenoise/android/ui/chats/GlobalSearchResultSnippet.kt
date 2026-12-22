@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import dev.ipf.whitenoise.android.core.SnippetHighlight
import dev.ipf.whitenoise.android.ui.EmojiShortcodes

private const val SNIPPET_LINES = 2

/** Keeps a match visible when the displayed mention would fill both lines of the normal paragraph. */
@Composable
internal fun GlobalSearchResultSnippet(
    snippet: SnippetHighlight,
    mentionRelabeled: Boolean,
) {
    val highlight = MaterialTheme.colorScheme.primary
    val content = EmojiShortcodes.content()
    val text = remember(snippet, highlight) { EmojiShortcodes.annotate(highlightedSnippet(snippet, highlight)) }
    val start = snippet.highlightStart
    if (!mentionRelabeled || start <= 0 || start >= snippet.highlightEnd) {
        SearchSnippetLines(text, content, SNIPPET_LINES)
        return
    }

    BoxWithConstraints {
        val placeholders =
            remember(text, content) {
                text.getStringAnnotations(EmojiShortcodes.inlineContentTag, 0, text.length).mapNotNull { range ->
                    content[range.item]?.placeholder?.let { AnnotatedString.Range(it, range.start, range.end) }
                }
            }
        val layout =
            rememberTextMeasurer().measure(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                overflow = TextOverflow.Ellipsis,
                maxLines = SNIPPET_LINES,
                placeholders = placeholders,
                constraints = Constraints(maxWidth = constraints.maxWidth, maxHeight = constraints.maxHeight),
            )
        if (layout.getLineEnd(layout.lineCount - 1, visibleEnd = true) > start) {
            SearchSnippetLines(text, content, SNIPPET_LINES)
        } else {
            val split = placeholders.firstOrNull { start in it.start until it.end }?.start ?: start
            Column {
                SearchSnippetLines(text.subSequence(0, split), content, 1)
                SearchSnippetLines(text.subSequence(split, text.length), content, 1)
            }
        }
    }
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
