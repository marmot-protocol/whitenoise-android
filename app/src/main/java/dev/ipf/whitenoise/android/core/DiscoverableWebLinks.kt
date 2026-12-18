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
    collectWebLinks(document, includeDetails = true, MarkdownInlineFfi::discoverableDestination).distinct()

/** Destinations eligible for the legacy preview inventory. */
internal fun inventoryWebLinks(document: MarkdownDocumentFfi): List<String> =
    collectWebLinks(document, includeDetails = false) { inline ->
        inline.takeUnless { it is MarkdownInlineFfi.Image }?.webDestinationOrNull()
    }

/** Walk the visible Markdown nodes using the caller's destination and disclosure rules. */
private fun collectWebLinks(
    document: MarkdownDocumentFfi,
    includeDetails: Boolean,
    destination: (MarkdownInlineFfi) -> String?,
): List<String> {
    val out = ArrayList<String>()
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
private fun collectFromBlock(
    block: MarkdownBlockFfi,
    out: MutableList<String>,
    depth: Int,
    includeDetails: Boolean,
    destination: (MarkdownInlineFfi) -> String?,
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
private fun collectTableInlines(
    block: MarkdownBlockFfi.Table,
    out: MutableList<String>,
    destination: (MarkdownInlineFfi) -> String?,
) {
    markdownVisibleSiblings(block.header).forEach { collectInlines(it.inlines, out, 0, destination) }
    markdownVisibleSiblings(block.rows).forEach { row ->
        markdownVisibleSiblings(row).forEach { collectInlines(it.inlines, out, 0, destination) }
    }
}

/** Collects media from the visible siblings of [inlines]. */
private fun collectInlines(
    inlines: List<MarkdownInlineFfi>,
    out: MutableList<String>,
    depth: Int,
    destination: (MarkdownInlineFfi) -> String?,
) = markdownVisibleSiblings(inlines).forEach { collectFromInline(it, out, depth, destination) }

/** Collects URLs from [inline] into [out], stopping past the inline depth limit. */
private fun collectFromInline(
    inline: MarkdownInlineFfi,
    out: MutableList<String>,
    depth: Int,
    destination: (MarkdownInlineFfi) -> String?,
) {
    if (markdownInlineDepthExceeded(depth)) return
    when (inline) {
        // Only destinations MDK labels `Web` are listed as openable links.
        is MarkdownInlineFfi.Link -> {
            destination(inline)?.let { addIfHttp(it, out) }
            collectInlines(inline.children, out, depth + 1, destination)
        }
        is MarkdownInlineFfi.Autolink, is MarkdownInlineFfi.Image -> destination(inline)?.let { addIfHttp(it, out) }
        is MarkdownInlineFfi.Emph -> collectInlines(inline.children, out, depth + 1, destination)
        is MarkdownInlineFfi.Strong -> collectInlines(inline.children, out, depth + 1, destination)
        is MarkdownInlineFfi.Strikethrough -> collectInlines(inline.children, out, depth + 1, destination)
        else -> Unit
    }
}

/** Keep only the web destinations supported by the link opener. */
private fun addIfHttp(
    candidate: String,
    out: MutableList<String>,
) {
    val trimmed = candidate.trim()
    if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
        out.add(trimmed)
    }
}

/** The destination a rendered link, autolink, or image can open. */
private fun MarkdownInlineFfi.discoverableDestination(): String? =
    when (this) {
        is MarkdownInlineFfi.Link -> verdict.discoverableDestination(classification)
        is MarkdownInlineFfi.Autolink -> verdict.discoverableDestination(classification)
        is MarkdownInlineFfi.Image -> webDestinationOrNull()
        else -> null
    }

/** Keep web links that need confirmation along with links that have a direct external verdict. */
private fun MarkdownLinkVerdictFfi.discoverableDestination(classification: MarkdownLinkDestinationKindFfi): String? =
    (this as? MarkdownLinkVerdictFfi.External)
        ?.takeIf { classification == MarkdownLinkDestinationKindFfi.WEB }
        ?.url
