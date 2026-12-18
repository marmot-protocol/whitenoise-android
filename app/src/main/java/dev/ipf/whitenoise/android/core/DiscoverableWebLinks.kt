package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi
import dev.ipf.whitenoise.android.ui.markdownDepthExceeded
import dev.ipf.whitenoise.android.ui.markdownInlineDepthExceeded
import dev.ipf.whitenoise.android.ui.markdownVisibleSiblings

/** Web destinations in the same visible Markdown tokens the chat renders. */
internal fun discoverableWebLinks(document: MarkdownDocumentFfi): List<String> =
    discoverableWebLinkTargets(document)
        .map { it.url }
        .distinct()

/** Preserve native disclosures for the Links tab, including different labels for the same destination. */
internal fun discoverableWebLinkTargets(document: MarkdownDocumentFfi): List<DiscoverableWebLink> =
    collectWebLinks(document, includeDetails = true, MarkdownInlineFfi::discoverableDestination)

/** Destinations eligible for the legacy preview inventory. */
internal fun inventoryWebLinks(document: MarkdownDocumentFfi): List<String> =
    collectWebLinks(document, includeDetails = false) { inline ->
        inline.takeUnless { it is MarkdownInlineFfi.Image }?.webDestinationOrNull()?.httpDestination()
    }

/** Walk the visible Markdown nodes using the caller's destination and disclosure rules. */
private fun <T> collectWebLinks(
    document: MarkdownDocumentFfi,
    includeDetails: Boolean,
    destination: (MarkdownInlineFfi) -> T?,
): List<T> {
    val out = ArrayList<T>()
    // Backstop below the depth caps: untrusted nesting must never crash the
    // process, even if a walker arm is later missed.
    try {
        markdownVisibleSiblings(document.blocks).forEach { collectFromBlock(it, out, 0, includeDetails, destination) }
    } catch (_: StackOverflowError) {
        // Keep whatever resolved before the overflow.
    }
    return out
}

/** Collects URLs from [block] into [out], stopping past the markdown depth limit. */
private fun <T> collectFromBlock(
    block: MarkdownBlockFfi,
    out: MutableList<T>,
    depth: Int,
    includeDetails: Boolean,
    destination: (MarkdownInlineFfi) -> T?,
) {
    if (markdownDepthExceeded(depth)) return
    when (block) {
        is MarkdownBlockFfi.Paragraph -> collectInlines(block.inlines, out, 0, destination)
        is MarkdownBlockFfi.Heading -> collectInlines(block.inlines, out, 0, destination)
        is MarkdownBlockFfi.BlockQuote ->
            markdownVisibleSiblings(block.blocks).forEach {
                collectFromBlock(it, out, depth + 1, includeDetails, destination)
            }
        is MarkdownBlockFfi.ListBlock ->
            markdownVisibleSiblings(block.items).forEach { item ->
                markdownVisibleSiblings(item.blocks).forEach {
                    collectFromBlock(it, out, depth + 1, includeDetails, destination)
                }
            }
        is MarkdownBlockFfi.Details ->
            if (includeDetails) {
                collectInlines(block.summary, out, 0, destination)
                markdownVisibleSiblings(block.body).forEach {
                    collectFromBlock(it, out, depth + 1, includeDetails, destination)
                }
            }
        is MarkdownBlockFfi.Table -> collectTableInlines(block, out, destination)
        else -> Unit
    }
}

/** Collect links from the visible header and body cells of a table. */
private fun <T> collectTableInlines(
    block: MarkdownBlockFfi.Table,
    out: MutableList<T>,
    destination: (MarkdownInlineFfi) -> T?,
) {
    markdownVisibleSiblings(block.header).forEach { collectInlines(it.inlines, out, 0, destination) }
    markdownVisibleSiblings(block.rows).forEach { row ->
        markdownVisibleSiblings(row).forEach { collectInlines(it.inlines, out, 0, destination) }
    }
}

/** Collects media from the visible siblings of [inlines]. */
private fun <T> collectInlines(
    inlines: List<MarkdownInlineFfi>,
    out: MutableList<T>,
    depth: Int,
    destination: (MarkdownInlineFfi) -> T?,
) = markdownVisibleSiblings(inlines).forEach { collectFromInline(it, out, depth, destination) }

/** Collects URLs from [inline] into [out], stopping past the inline depth limit. */
private fun <T> collectFromInline(
    inline: MarkdownInlineFfi,
    out: MutableList<T>,
    depth: Int,
    destination: (MarkdownInlineFfi) -> T?,
) {
    if (markdownInlineDepthExceeded(depth)) return
    when (inline) {
        // Only destinations MDK labels `Web` are listed as openable links.
        is MarkdownInlineFfi.Link -> {
            destination(inline)?.let(out::add)
            collectInlines(inline.children, out, depth + 1, destination)
        }
        is MarkdownInlineFfi.Autolink, is MarkdownInlineFfi.Image -> destination(inline)?.let(out::add)
        is MarkdownInlineFfi.Emph -> collectInlines(inline.children, out, depth + 1, destination)
        is MarkdownInlineFfi.Strong -> collectInlines(inline.children, out, depth + 1, destination)
        is MarkdownInlineFfi.Strikethrough -> collectInlines(inline.children, out, depth + 1, destination)
        else -> Unit
    }
}

/** Keep only the web destinations supported by the link opener. */
private fun String.httpDestination(): String? =
    trim().takeIf {
        it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
    }

/** The destination a rendered link, autolink, or image can open. */
private fun MarkdownInlineFfi.discoverableDestination(): DiscoverableWebLink? =
    when (this) {
        is MarkdownInlineFfi.Link -> verdict.webLinkTarget(classification)
        is MarkdownInlineFfi.Autolink -> verdict.webLinkTarget(classification)
        is MarkdownInlineFfi.Image -> webDestinationOrNull()?.httpDestination()?.let { DiscoverableWebLink(it) }
        else -> null
    }

/** Keep web links that need confirmation along with links that have a direct external verdict. */
private fun MarkdownLinkVerdictFfi.webLinkTarget(kind: MarkdownLinkDestinationKindFfi): DiscoverableWebLink? {
    if (kind != MarkdownLinkDestinationKindFfi.WEB) return null
    val external = this as? MarkdownLinkVerdictFfi.External
    return external?.url?.httpDestination()?.let { DiscoverableWebLink(it, external) }
}
