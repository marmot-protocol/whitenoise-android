@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDirection
import dev.ipf.marmotkit.MarkdownInlineFfi

/** An opt-in image slot for the public post reader. Chat Markdown keeps its link-only rendering. */
@Immutable
internal class MarkdownInlineMedia(
    val resolve: (MarkdownInlineFfi) -> String?,
    val render: @Composable (url: String, altText: String?) -> Unit,
)

internal val LocalMarkdownInlineMedia = staticCompositionLocalOf<MarkdownInlineMedia?> { null }
internal val LocalMarkdownTextDirection = staticCompositionLocalOf { TextDirection.Unspecified }

/** Lets the reader set a body default while keeping explicit code and reference directions. */
internal fun TextStyle.withMarkdownTextDirection(direction: TextDirection): TextStyle =
    if (textDirection == TextDirection.Unspecified) copy(textDirection = direction) else this

private const val IMAGE_ALT_MAX_LENGTH = 256

private data class InlineMediaPart(
    val inline: MarkdownInlineFfi,
    val url: String? = null,
)

/** Separates eligible media without dropping the style on surrounding text. */
private fun splitInlineMedia(
    inlines: List<MarkdownInlineFfi>,
    resolve: (MarkdownInlineFfi) -> String?,
    depth: Int = 0,
): List<InlineMediaPart> =
    if (depth >= MARKDOWN_MAX_INLINE_DEPTH) {
        inlines.map(::InlineMediaPart)
    } else {
        inlines.flatMap { inline ->
            val url = resolve(inline)
            when {
                url != null -> listOf(InlineMediaPart(inline, url))
                inline is MarkdownInlineFfi.Emph ->
                    splitInlineMedia(inline.children, resolve, depth + 1)
                        .withStyle(inline) { inline.copy(children = it) }
                inline is MarkdownInlineFfi.Strong ->
                    splitInlineMedia(inline.children, resolve, depth + 1)
                        .withStyle(inline) { inline.copy(children = it) }
                inline is MarkdownInlineFfi.Strikethrough ->
                    splitInlineMedia(inline.children, resolve, depth + 1)
                        .withStyle(inline) { inline.copy(children = it) }
                inline is MarkdownInlineFfi.Link ->
                    listOf(InlineMediaPart(inline)) +
                        splitInlineMedia(inline.children, resolve, depth + 1)
                            .filter { it.url != null && it.inline is MarkdownInlineFfi.Image }
                else -> listOf(InlineMediaPart(inline))
            }
        }
    }

/** Restores the outer style to each text run while leaving image panes outside the span. */
private fun List<InlineMediaPart>.withStyle(
    original: MarkdownInlineFfi,
    wrap: (List<MarkdownInlineFfi>) -> MarkdownInlineFfi,
): List<InlineMediaPart> {
    if (none { it.url != null }) return listOf(InlineMediaPart(original))
    return textAndImageRuns().map { run ->
        if (run.first().url != null) run.single() else InlineMediaPart(wrap(run.map { it.inline }))
    }
}

/** Groups adjacent text pieces while leaving each image in its own run. */
private fun List<InlineMediaPart>.textAndImageRuns(): List<List<InlineMediaPart>> =
    buildList {
        val text = mutableListOf<InlineMediaPart>()
        for (part in this@textAndImageRuns) {
            if (part.url == null) {
                text.add(part)
            } else {
                if (text.isNotEmpty()) add(text.toList())
                text.clear()
                add(listOf(part))
            }
        }
        if (text.isNotEmpty()) add(text)
    }

/** Draws eligible images between text runs and preserves the text-only path for other callers. */
@Composable
internal fun MarkdownTextWithInlineMedia(
    inlines: List<MarkdownInlineFfi>,
    renderText: @Composable (List<MarkdownInlineFfi>, Int?) -> Unit,
) {
    val media = LocalMarkdownInlineMedia.current
    val parts = remember(inlines, media?.resolve) { media?.let { splitInlineMedia(inlines, it.resolve) } }
    if (media == null || parts == null || parts.none { it.url != null }) {
        renderText(inlines, null)
        return
    }

    val runs = remember(parts) { parts.textAndImageRuns() }
    Column {
        runs.forEachIndexed { index, run ->
            val part = run.first()
            val url = part.url
            if (url == null) {
                val text = run.map { it.inline }
                if (text.any { it.hasInlineMediaNeighborText() }) renderText(text, index)
            } else {
                val alt =
                    (part.inline as? MarkdownInlineFfi.Image)?.alt?.let {
                        markdownSafeDisplayText(markdownInlinePlainText(it), IMAGE_ALT_MAX_LENGTH)
                    }
                media.render(url, alt)
            }
        }
    }
}

/** Avoids leaving empty text rows when line breaks sit next to a standalone image. */
private fun MarkdownInlineFfi.hasInlineMediaNeighborText(): Boolean =
    when (this) {
        is MarkdownInlineFfi.Text -> content.isNotBlank()
        MarkdownInlineFfi.SoftBreak, MarkdownInlineFfi.HardBreak -> false
        else -> true
    }
