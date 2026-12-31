package dev.ipf.whitenoise.android.ui.conversation.nostr

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.ui.MARKDOWN_MAX_BLOCK_DEPTH
import dev.ipf.whitenoise.android.ui.MARKDOWN_MAX_CONTAINER_SIBLINGS
import dev.ipf.whitenoise.android.ui.MARKDOWN_MAX_INLINE_DEPTH
import dev.ipf.whitenoise.android.ui.MARKDOWN_MAX_TABLE_CELLS
import dev.ipf.whitenoise.android.ui.MARKDOWN_MAX_TABLE_COLUMNS
import dev.ipf.whitenoise.android.ui.markdownDocumentToPreviewText

/** Fall back to complete plain text when a complex tree would exceed the shared renderer's safety windows. */
internal fun nostrReaderCanFormat(document: MarkdownDocumentFfi): Boolean {
    val complete = !document.truncated
    return complete && document.blocks.all { readerBlockFits(it, 0) }
}

private fun readerBlockFits(
    block: MarkdownBlockFfi,
    depth: Int,
): Boolean {
    if (depth >= MARKDOWN_MAX_BLOCK_DEPTH) return false
    return readerStructureFits(block, depth) && readerBlockBudgetFits(block, depth)
}

private fun readerStructureFits(
    block: MarkdownBlockFfi,
    depth: Int,
): Boolean {
    fun children(blocks: List<MarkdownBlockFfi>): Boolean {
        val bounded = blocks.size <= MARKDOWN_MAX_CONTAINER_SIBLINGS
        return bounded && blocks.all { readerBlockFits(it, depth + 1) }
    }

    fun inlines(values: List<MarkdownInlineFfi>) = values.all { readerInlineFits(it, 0) }
    return when (block) {
        is MarkdownBlockFfi.Paragraph -> inlines(block.inlines)
        is MarkdownBlockFfi.Heading -> inlines(block.inlines)
        is MarkdownBlockFfi.BlockQuote -> children(block.blocks)
        is MarkdownBlockFfi.Details -> inlines(block.summary) && children(block.body)
        is MarkdownBlockFfi.ListBlock ->
            block.items.size <= MARKDOWN_MAX_CONTAINER_SIBLINGS && block.items.all { children(it.blocks) }
        is MarkdownBlockFfi.Table -> readerTableFits(block)
        else -> true
    }
}

private fun readerTableFits(block: MarkdownBlockFfi.Table): Boolean =
    block.header.size <= MARKDOWN_MAX_TABLE_COLUMNS &&
        block.rows.all { it.size <= MARKDOWN_MAX_TABLE_COLUMNS } &&
        block.header.size + block.rows.sumOf { it.size } <= MARKDOWN_MAX_TABLE_CELLS &&
        (block.header + block.rows.flatten()).all { cell -> cell.inlines.all { readerInlineFits(it, 0) } }

private fun readerBlockBudgetFits(
    block: MarkdownBlockFfi,
    depth: Int,
): Boolean {
    val complex =
        block is MarkdownBlockFfi.BlockQuote ||
            block is MarkdownBlockFfi.Details ||
            block is MarkdownBlockFfi.ListBlock ||
            block is MarkdownBlockFfi.Table
    if (!complex && depth == 0) return true
    val preview =
        markdownDocumentToPreviewText(
            MarkdownDocumentFfi(listOf(block), false, byteArrayOf()),
            READER_TEXT_BUDGET + 1,
        )
    return preview.length <= READER_TEXT_BUDGET
}

private fun readerInlineFits(
    inline: MarkdownInlineFfi,
    depth: Int,
): Boolean {
    if (depth >= MARKDOWN_MAX_INLINE_DEPTH) return false
    val children = readerInlineChildren(inline)
    return children.size <= MARKDOWN_MAX_CONTAINER_SIBLINGS && children.all { readerInlineFits(it, depth + 1) }
}

/** Lists the children shared by inline placement and the reader's formatting bounds. */
internal fun readerInlineChildren(inline: MarkdownInlineFfi): List<MarkdownInlineFfi> =
    when (inline) {
        is MarkdownInlineFfi.Emph -> inline.children
        is MarkdownInlineFfi.Strong -> inline.children
        is MarkdownInlineFfi.Strikethrough -> inline.children
        is MarkdownInlineFfi.Link -> inline.children
        is MarkdownInlineFfi.Image -> inline.alt
        else -> emptyList()
    }
