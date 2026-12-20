package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownListItemFfi

/**
 * The single empty Markdown AST every locally synthesized record shares.
 *
 * [MarkdownDocumentFfi] is a UniFFI data class whose `blankLinesBefore` field
 * is a `ByteArray`, and generated `equals` compares an array by identity. A
 * freshly allocated `ByteArray(0)` per projection therefore makes two
 * value-identical records unequal, which in turn makes the enclosing
 * [dev.ipf.whitenoise.android.state.ChatListItem] unequal and defeats Compose
 * skipping for every row the projection rebuilds. Sharing one instance keeps
 * repeated projections of unchanged rows structurally equal.
 *
 * MDK records are treated as immutable values across the app (rebuilt with
 * `copy`, never mutated in place), so a shared instance is safe to hand to any
 * number of records.
 */
internal val EMPTY_MARKDOWN_DOCUMENT: MarkdownDocumentFfi =
    MarkdownDocumentFfi(
        truncated = false,
        blocks = emptyList(),
        blankLinesBefore = ByteArray(0),
    )

/**
 * Whether two Markdown documents describe the same content.
 *
 * Generated `equals` compares every `blankLinesBefore` array by identity, so two reads of the same
 * text are never equal. This compares those arrays by content at every level that carries one:
 * the document, list items, block quotes and details bodies. Every other node has no array and
 * keeps its generated structural `equals`.
 */
internal fun markdownDocumentsContentEqual(
    a: MarkdownDocumentFfi,
    b: MarkdownDocumentFfi,
): Boolean =
    a === b ||
        (
            a.truncated == b.truncated &&
                a.blankLinesBefore.contentEquals(b.blankLinesBefore) &&
                markdownBlocksContentEqual(a.blocks, b.blocks)
        )

/** Pairs sibling blocks in order; a different count is never equal. */
private fun markdownBlocksContentEqual(
    a: List<MarkdownBlockFfi>,
    b: List<MarkdownBlockFfi>,
): Boolean = a.size == b.size && a.indices.all { markdownBlockContentEqual(a[it], b[it]) }

/** Compares the block variants that carry arrays by content and every other variant structurally. */
private fun markdownBlockContentEqual(
    a: MarkdownBlockFfi,
    b: MarkdownBlockFfi,
): Boolean =
    when (a) {
        is MarkdownBlockFfi.BlockQuote ->
            b is MarkdownBlockFfi.BlockQuote &&
                a.blankLinesBefore.contentEquals(b.blankLinesBefore) &&
                markdownBlocksContentEqual(a.blocks, b.blocks)
        is MarkdownBlockFfi.Details -> b is MarkdownBlockFfi.Details && markdownDetailsContentEqual(a, b)
        is MarkdownBlockFfi.ListBlock -> b is MarkdownBlockFfi.ListBlock && markdownListsContentEqual(a, b)
        else -> a == b
    }

/** Compares a details block's state, summary and body, with its body gaps by content. */
private fun markdownDetailsContentEqual(
    a: MarkdownBlockFfi.Details,
    b: MarkdownBlockFfi.Details,
): Boolean =
    a.open == b.open &&
        a.summary == b.summary &&
        a.blankLinesBefore.contentEquals(b.blankLinesBefore) &&
        markdownBlocksContentEqual(a.body, b.body)

/** Compares a list's marker, spacing and items, with each item's gaps by content. */
private fun markdownListsContentEqual(
    a: MarkdownBlockFfi.ListBlock,
    b: MarkdownBlockFfi.ListBlock,
): Boolean =
    a.kind == b.kind &&
        a.tight == b.tight &&
        a.items.size == b.items.size &&
        a.items.indices.all { markdownListItemsContentEqual(a.items[it], b.items[it]) }

/** Compares one list item's task state, gaps and child blocks. */
private fun markdownListItemsContentEqual(
    a: MarkdownListItemFfi,
    b: MarkdownListItemFfi,
): Boolean =
    a.checked == b.checked &&
        a.blankLinesBefore.contentEquals(b.blankLinesBefore) &&
        markdownBlocksContentEqual(a.blocks, b.blocks)
