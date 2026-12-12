package dev.ipf.whitenoise.android.ui

import dev.ipf.marmotkit.MarkdownAlignmentFfi
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownCodeBlockKindFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownListItemFfi
import dev.ipf.marmotkit.MarkdownListKindFfi
import dev.ipf.marmotkit.MarkdownNostrEntityFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.marmotkit.MarkdownTableCellFfi

/** Concise Markdown FFI AST builders for JVM tests; each call constructs fresh document and byte-array instances. */
internal fun mdDoc(
    vararg blocks: MarkdownBlockFfi,
    truncated: Boolean = false,
) = mdDoc(blocks = blocks.toList(), truncated = truncated)

internal fun mdDoc(
    blocks: List<MarkdownBlockFfi>,
    truncated: Boolean = false,
) = MarkdownDocumentFfi(blocks = blocks, truncated = truncated, blankLinesBefore = ByteArray(0))

internal fun mdHeading(
    level: UByte,
    text: String,
) = MarkdownBlockFfi.Heading(level = level, inlines = listOf(MarkdownInlineFfi.Text(text)))

internal fun mdParagraph(text: String) = MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text(text)))

internal fun mdParagraph(vararg inlines: MarkdownInlineFfi) = MarkdownBlockFfi.Paragraph(inlines.toList())

internal fun mdParagraph(inlines: List<MarkdownInlineFfi>) = MarkdownBlockFfi.Paragraph(inlines)

internal fun mdParagraphDoc(text: String) = mdDoc(mdParagraph(text))

internal fun mdParagraphDoc(vararg inlines: MarkdownInlineFfi) = mdDoc(mdParagraph(*inlines))

internal fun mdQuote(vararg blocks: MarkdownBlockFfi) = mdQuote(blocks.toList())

internal fun mdQuote(blocks: List<MarkdownBlockFfi>) =
    MarkdownBlockFfi.BlockQuote(
        blocks = blocks,
        blankLinesBefore = ByteArray(0),
    )

internal fun mdCodeBlock(
    content: String,
    info: String = "",
    kind: MarkdownCodeBlockKindFfi = MarkdownCodeBlockKindFfi.FENCED,
) = MarkdownBlockFfi.CodeBlock(kind = kind, info = info, content = content)

internal fun mdListItem(
    vararg blocks: MarkdownBlockFfi,
    checked: Boolean? = null,
) = mdListItem(blocks = blocks.toList(), checked = checked)

internal fun mdListItem(
    blocks: List<MarkdownBlockFfi>,
    checked: Boolean? = null,
) = MarkdownListItemFfi(blocks = blocks, checked = checked, blankLinesBefore = ByteArray(0))

internal fun mdBulletList(
    vararg items: MarkdownListItemFfi,
    marker: String = "-",
    tight: Boolean = true,
) = mdBulletList(items = items.toList(), marker = marker, tight = tight)

internal fun mdBulletList(
    items: List<MarkdownListItemFfi>,
    marker: String = "-",
    tight: Boolean = true,
) = MarkdownBlockFfi.ListBlock(kind = MarkdownListKindFfi.Bullet(marker), tight = tight, items = items)

internal fun mdCell(text: String) = MarkdownTableCellFfi(listOf(MarkdownInlineFfi.Text(text)))

internal fun mdCell(vararg inlines: MarkdownInlineFfi) = MarkdownTableCellFfi(inlines.toList())

internal fun mdTable(
    header: List<MarkdownTableCellFfi>,
    rows: List<List<MarkdownTableCellFfi>>,
    alignments: List<MarkdownAlignmentFfi> = List(header.size) { MarkdownAlignmentFfi.NONE },
) = MarkdownBlockFfi.Table(alignments = alignments, header = header, rows = rows)

internal fun mdText(content: String) = MarkdownInlineFfi.Text(content)

internal fun mdCode(content: String) = MarkdownInlineFfi.Code(content)

internal fun mdStrong(text: String) = MarkdownInlineFfi.Strong(listOf(MarkdownInlineFfi.Text(text)))

internal fun mdStrong(vararg children: MarkdownInlineFfi) = MarkdownInlineFfi.Strong(children.toList())

internal fun mdEmph(text: String) = MarkdownInlineFfi.Emph(listOf(MarkdownInlineFfi.Text(text)))

internal fun mdEmph(vararg children: MarkdownInlineFfi) = MarkdownInlineFfi.Emph(children.toList())

internal fun mdStrike(text: String) = MarkdownInlineFfi.Strikethrough(listOf(MarkdownInlineFfi.Text(text)))

internal fun mdLink(
    dest: String,
    label: String = dest,
    classification: MarkdownLinkDestinationKindFfi = MarkdownLinkDestinationKindFfi.WEB,
) = mdLink(dest, listOf(MarkdownInlineFfi.Text(label)), classification)

internal fun mdLink(
    dest: String,
    children: List<MarkdownInlineFfi>,
    classification: MarkdownLinkDestinationKindFfi = MarkdownLinkDestinationKindFfi.WEB,
) = MarkdownInlineFfi.Link(dest = dest, title = null, children = children, classification = classification)

internal fun mdAutolink(
    url: String,
    kind: MarkdownAutolinkKindFfi = MarkdownAutolinkKindFfi.URI,
    classification: MarkdownLinkDestinationKindFfi = MarkdownLinkDestinationKindFfi.WEB,
) = MarkdownInlineFfi.Autolink(url = url, kind = kind, classification = classification)

internal fun mdImage(
    dest: String,
    alt: String? = null,
    classification: MarkdownLinkDestinationKindFfi = MarkdownLinkDestinationKindFfi.WEB,
) = MarkdownInlineFfi.Image(
    dest = dest,
    title = null,
    alt = alt?.let { listOf(MarkdownInlineFfi.Text(it)) } ?: emptyList(),
    classification = classification,
)

internal fun mdMention(
    bech32: String,
    hrp: MarkdownNostrHrpFfi = MarkdownNostrHrpFfi.NPUB,
) = MarkdownInlineFfi.NostrMention(MarkdownNostrEntityFfi(hrp, bech32))

internal fun mdNostrUri(
    bech32: String,
    hrp: MarkdownNostrHrpFfi = MarkdownNostrHrpFfi.NOTE,
) = MarkdownInlineFfi.NostrUri(MarkdownNostrEntityFfi(hrp, bech32))
