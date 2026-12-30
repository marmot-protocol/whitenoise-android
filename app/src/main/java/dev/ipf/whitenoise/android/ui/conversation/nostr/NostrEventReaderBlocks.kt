package dev.ipf.whitenoise.android.ui.conversation.nostr

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.ui.MARKDOWN_MAX_INLINE_DEPTH

/** Retains the native parsed document while bounding the text measured by each lazy item. */
internal fun nostrReaderBlocks(document: MarkdownDocumentFfi): List<MarkdownBlockFfi> =
    document.blocks.flatMap { block ->
        when (block) {
            is MarkdownBlockFfi.Paragraph -> readerInlineGroups(block.inlines).map { block.copy(inlines = it) }
            is MarkdownBlockFfi.Heading -> readerInlineGroups(block.inlines).map { block.copy(inlines = it) }
            is MarkdownBlockFfi.CodeBlock ->
                nostrReaderTextChunks(block.content, keepSlashWithFollowingText = true).map { block.copy(content = it) }
            is MarkdownBlockFfi.MathBlock ->
                nostrReaderTextChunks(block.content, keepSlashWithFollowingText = true).map { block.copy(content = it) }
            else -> listOf(block)
        }
    }

/** Bounds lazy-item work without losing text; slash runs stay with following code unless they exceed the budget. */
internal fun nostrReaderTextChunks(
    text: String,
    keepSlashWithFollowingText: Boolean = false,
): List<String> {
    if (text.isEmpty()) return emptyList()
    val chunks = mutableListOf<String>()
    var start = 0
    while (start < text.length) {
        var end = minOf(start + READER_TEXT_BUDGET, text.length)
        if (end < text.length) {
            val boundary = maxOf(text.lastIndexOf('\n', end - 1), text.lastIndexOf(' ', end - 1))
            if (boundary >= start + READER_TEXT_BUDGET / 2) end = boundary + 1
            if (Character.isLowSurrogate(text[end]) && Character.isHighSurrogate(text[end - 1])) end--
            if (keepSlashWithFollowingText) {
                val boundedEnd = end
                while (end > start + 1 && text[end - 1] == '/' && text[end] !in "\r\n") end--
                // A run larger than one item cannot stay atomic; retain the budget instead of emitting singleton items.
                if (end == start + 1 && text[start] == '/') end = boundedEnd
            }
        }
        chunks += text.substring(start, end)
        start = end
    }
    return chunks
}

private fun readerInlineGroups(inlines: List<MarkdownInlineFfi>): List<List<MarkdownInlineFfi>> {
    val groups = mutableListOf<List<MarkdownInlineFfi>>()
    val group = mutableListOf<MarkdownInlineFfi>()
    var size = 0
    inlines.flatMap { readerInlineFragments(it, 0) }.forEach { inline ->
        val nextSize = inlineTextSize(inline, 0)
        if (group.isNotEmpty() && (size + nextSize > READER_TEXT_BUDGET || group.size >= READER_INLINE_BUDGET)) {
            groups += group.toList()
            group.clear()
            size = 0
        }
        group += inline
        size += nextSize
    }
    if (group.isNotEmpty()) groups += group
    return groups
}

/** Wrapper copies retain native styling and the original link destination; Nostr entities remain atomic. */
private fun readerInlineFragments(
    inline: MarkdownInlineFfi,
    depth: Int,
): List<MarkdownInlineFfi> {
    if (depth >= READER_SPLIT_DEPTH_LIMIT) return listOf(inline)

    fun children(values: List<MarkdownInlineFfi>) = values.flatMap { readerInlineFragments(it, depth + 1) }
    return when (inline) {
        is MarkdownInlineFfi.Text -> nostrReaderTextChunks(inline.content).map { inline.copy(content = it) }
        is MarkdownInlineFfi.Code -> nostrReaderTextChunks(inline.content).map { inline.copy(content = it) }
        is MarkdownInlineFfi.Math -> nostrReaderTextChunks(inline.content).map { inline.copy(content = it) }
        is MarkdownInlineFfi.Emph -> children(inline.children).map { inline.copy(children = listOf(it)) }
        is MarkdownInlineFfi.Strong -> children(inline.children).map { inline.copy(children = listOf(it)) }
        is MarkdownInlineFfi.Strikethrough -> children(inline.children).map { inline.copy(children = listOf(it)) }
        is MarkdownInlineFfi.Link ->
            if (nostrInlineImageDestination(inline) != null || readerKeepsLinkedImageTogether(inline, depth)) {
                listOf(inline)
            } else {
                children(inline.children).map { inline.copy(children = listOf(it)) }
            }
        else -> listOf(inline)
    }
}

/** Keeps the surrounding label together so inline rendering sees which text belongs to the image's link. */
private fun readerKeepsLinkedImageTogether(
    link: MarkdownInlineFfi.Link,
    depth: Int,
): Boolean =
    inlineTextSize(link, depth) <= READER_TEXT_BUDGET &&
        link.children.any { readerHasImage(it, depth + 1) }

/** Finds image syntax under styled text while staying within the renderer's inline depth. */
private fun readerHasImage(
    inline: MarkdownInlineFfi,
    depth: Int,
): Boolean =
    depth < MARKDOWN_MAX_INLINE_DEPTH &&
        (inline is MarkdownInlineFfi.Image || readerInlineChildren(inline).any { readerHasImage(it, depth + 1) })

private fun inlineTextSize(
    inline: MarkdownInlineFfi,
    depth: Int,
): Int {
    if (depth >= READER_SPLIT_DEPTH_LIMIT) return 1

    fun size(children: List<MarkdownInlineFfi>) = children.sumOf { inlineTextSize(it, depth + 1) }
    return when (inline) {
        is MarkdownInlineFfi.Text -> inline.content.length
        is MarkdownInlineFfi.Code -> inline.content.length
        is MarkdownInlineFfi.Math -> inline.content.length
        is MarkdownInlineFfi.Emph -> size(inline.children)
        is MarkdownInlineFfi.Strong -> size(inline.children)
        is MarkdownInlineFfi.Strikethrough -> size(inline.children)
        is MarkdownInlineFfi.Link -> size(inline.children)
        else -> 1
    }
}

internal const val READER_TEXT_BUDGET = 4096
private const val READER_INLINE_BUDGET = 128
private const val READER_SPLIT_DEPTH_LIMIT = 64
