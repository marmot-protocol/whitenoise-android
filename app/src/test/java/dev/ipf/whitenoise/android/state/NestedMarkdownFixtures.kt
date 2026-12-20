package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownListItemFfi
import dev.ipf.marmotkit.MarkdownListKindFfi

/**
 * A freshly allocated document that uses every Markdown node carrying a `blankLinesBefore` array: the document,
 * a list item, a block quote and a details body. Each call allocates new arrays, like a native read does, so two
 * calls give documents with the same content whose generated `equals` is false.
 */
internal fun stateBNestedMarkdown(
    text: String = "item",
    quoteGap: Byte = 0,
): MarkdownDocumentFfi {
    val paragraph = MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text(text)))
    return MarkdownDocumentFfi(
        blocks =
            listOf(
                MarkdownBlockFfi.ListBlock(
                    kind = MarkdownListKindFfi.Bullet("-"),
                    tight = true,
                    items =
                        listOf(
                            MarkdownListItemFfi(
                                blocks = listOf(paragraph),
                                checked = null,
                                blankLinesBefore = byteArrayOf(0),
                            ),
                        ),
                ),
                MarkdownBlockFfi.BlockQuote(
                    blocks = listOf(paragraph, paragraph),
                    blankLinesBefore = byteArrayOf(0, quoteGap),
                ),
                MarkdownBlockFfi.Details(
                    summary = listOf(MarkdownInlineFfi.Text("more")),
                    open = false,
                    body = listOf(paragraph),
                    blankLinesBefore = byteArrayOf(0),
                ),
            ),
        truncated = false,
        blankLinesBefore = byteArrayOf(0, 1, 1),
    )
}
