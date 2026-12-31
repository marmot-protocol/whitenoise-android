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
import dev.ipf.marmotkit.MarkdownLinkConfirmationReasonFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi
import dev.ipf.whitenoise.android.core.classifiedWebDestination
import dev.ipf.whitenoise.android.core.webDestinationOrNull
import dev.ipf.whitenoise.android.ui.conversation.nostr.nostrMediaComparisonUri
import dev.ipf.whitenoise.android.ui.conversation.nostr.safeNostrMediaUrl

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
                url != null &&
                    inline is MarkdownInlineFfi.Link &&
                    (inline.webDestinationOrNull() == null || markdownInlinePlainText(inline.children) != url) ->
                    listOf(InlineMediaPart(inline), InlineMediaPart(inline, url))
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
                inline is MarkdownInlineFfi.Link -> splitLinkedImage(inline, resolve, depth + 1)
                else -> listOf(InlineMediaPart(inline))
            }
        }
    }

/** Preserves surrounding labels and links to a separate destination. */
private fun splitLinkedImage(
    link: MarkdownInlineFfi.Link,
    resolve: (MarkdownInlineFfi) -> String?,
    depth: Int,
): List<InlineMediaPart> {
    val imageOnly: (MarkdownInlineFfi) -> String? = { child ->
        if (child is MarkdownInlineFfi.Image) resolve(child) else null
    }
    val parts = splitInlineMedia(link.children, imageOnly, depth)
    val images = parts.filter { it.url != null }
    val hasVisibleLabel = parts.any { it.url == null && it.inline.hasInlineMediaNeighborText() }
    val redundantLink = images.singleOrNull()?.url?.let(link::isRedundantImageLink) == true
    return when {
        images.isEmpty() -> listOf(InlineMediaPart(link))
        !hasVisibleLabel && redundantLink -> images
        !hasVisibleLabel -> listOf(InlineMediaPart(link)) + images
        else -> parts.withStyle(link, link::withVisibleLabel)
    }
}

/** An image can replace its link only when that link would add no destination or host warning. */
private fun MarkdownInlineFfi.Link.isRedundantImageLink(imageUrl: String): Boolean {
    val external = verdict as? MarkdownLinkVerdictFfi.External ?: return false
    val destination = classifiedWebDestination()?.let(::safeNostrMediaUrl) ?: return false
    return external.confirmationReasons.all { it == MarkdownLinkConfirmationReasonFfi.LABEL_NOT_URL } &&
        nostrMediaComparisonUri(destination) == nostrMediaComparisonUri(imageUrl)
}

/** Separates a linked image from its authored label before the reader chunks that label. */
internal fun linkedImageFragments(
    link: MarkdownInlineFfi.Link,
    resolve: (MarkdownInlineFfi) -> String?,
    depth: Int,
): List<MarkdownInlineFfi> {
    val parts = splitLinkedImage(link, resolve, depth + 1)
    // Keep image-only links to separate destinations intact so the alt label remains actionable.
    return if (parts.any { it.inline === link }) listOf(link) else parts.map { it.inline }
}

/** Carries the authored label's confirmation to each visible fragment of a link. */
private fun MarkdownInlineFfi.Link.withVisibleLabel(label: List<MarkdownInlineFfi>): MarkdownInlineFfi.Link {
    val external = verdict as? MarkdownLinkVerdictFfi.External
    val needsOriginalConfirmation =
        external != null &&
            external.confirmationReasons.isEmpty() &&
            shouldConfirmMarkdownLink(markdownInlinePlainText(children), external.url)
    val fragmentVerdict =
        if (external != null && needsOriginalConfirmation) {
            external.copy(confirmationReasons = listOf(MarkdownLinkConfirmationReasonFfi.LABEL_NOT_URL))
        } else {
            verdict
        }
    return copy(children = label, verdict = fragmentVerdict)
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

/** Finds visible text beside images without giving styled whitespace its own row. */
private fun MarkdownInlineFfi.hasInlineMediaNeighborText(depth: Int = 0): Boolean {
    if (markdownInlineDepthExceeded(depth)) return false
    return when (this) {
        is MarkdownInlineFfi.Text -> content.isNotBlank()
        is MarkdownInlineFfi.Emph -> children.any { it.hasInlineMediaNeighborText(depth + 1) }
        is MarkdownInlineFfi.Strong -> children.any { it.hasInlineMediaNeighborText(depth + 1) }
        is MarkdownInlineFfi.Strikethrough -> children.any { it.hasInlineMediaNeighborText(depth + 1) }
        is MarkdownInlineFfi.Link ->
            if (children.isEmpty()) dest.isNotBlank() else children.any { it.hasInlineMediaNeighborText(depth + 1) }
        MarkdownInlineFfi.SoftBreak, MarkdownInlineFfi.HardBreak -> false
        else -> true
    }
}
