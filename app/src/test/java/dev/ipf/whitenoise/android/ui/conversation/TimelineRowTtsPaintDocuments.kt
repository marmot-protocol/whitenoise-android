package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownListItemFfi
import dev.ipf.marmotkit.MarkdownListKindFfi
import dev.ipf.whitenoise.android.ui.linkFixture

/** Mirrors the shapes a tester actually reads aloud: a heading, emphasis, inline code, a link, a list, and a quote. */
internal fun richPaintDocument() =
    MarkdownDocumentFfi(
        truncated = false,
        blankLinesBefore = byteArrayOf(0, 0, 0, 0),
        blocks =
            listOf(
                MarkdownBlockFfi.Heading(
                    level = 1u,
                    inlines = listOf(MarkdownInlineFfi.Text("Release notes")),
                ),
                MarkdownBlockFfi.Paragraph(
                    inlines =
                        listOf(
                            MarkdownInlineFfi.Text("Important "),
                            MarkdownInlineFfi.Strong(listOf(MarkdownInlineFfi.Text("bright"))),
                            MarkdownInlineFfi.Text(" details with "),
                            MarkdownInlineFfi.Code("code"),
                            MarkdownInlineFfi.Text(" and "),
                            linkFixture(
                                dest = "https://example.com/docs",
                                title = null,
                                children = listOf(MarkdownInlineFfi.Text("a link")),
                                classification = MarkdownLinkDestinationKindFfi.WEB,
                            ),
                            MarkdownInlineFfi.Text("."),
                        ),
                ),
                MarkdownBlockFfi.ListBlock(
                    kind = MarkdownListKindFfi.Bullet("-"),
                    tight = true,
                    items =
                        listOf(
                            MarkdownListItemFfi(
                                blocks =
                                    listOf(
                                        MarkdownBlockFfi.Paragraph(
                                            inlines = listOf(MarkdownInlineFfi.Text("First item.")),
                                        ),
                                    ),
                                checked = null,
                                blankLinesBefore = byteArrayOf(0),
                            ),
                        ),
                ),
                MarkdownBlockFfi.BlockQuote(
                    blocks =
                        listOf(
                            MarkdownBlockFfi.Paragraph(
                                inlines = listOf(MarkdownInlineFfi.Text("A quoted line.")),
                            ),
                        ),
                    blankLinesBefore = byteArrayOf(0),
                ),
            ),
    )

/** Keeps tokenized and untokenized production-row fixtures on the same document shapes. */
internal fun emptyPaintDocument() =
    MarkdownDocumentFfi(
        truncated = false,
        blankLinesBefore = byteArrayOf(),
        blocks = emptyList(),
    )

internal fun plainPaintDocument(text: String) =
    MarkdownDocumentFfi(
        truncated = false,
        blankLinesBefore = byteArrayOf(),
        blocks =
            listOf(
                MarkdownBlockFfi.Paragraph(
                    inlines = listOf(MarkdownInlineFfi.Text(text)),
                ),
            ),
    )

/** Builds a received message record whose plain-text body is painted as a speakable document. */
internal fun speakablePaintRecord(
    messageIdHex: String,
    plaintext: String,
    groupIdHex: String,
    sender: String,
) = ConversationCoreRecords.received(
    messageIdHex,
    plaintext,
    sender = sender,
    groupIdHex = groupIdHex,
    contentTokens = plainPaintDocument(plaintext),
)
