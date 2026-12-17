package dev.ipf.whitenoise.android.ui

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The chat-list preview flattener: one inline run per document, blocks joined by single spaces, links inert. */
class MarkdownPreviewTextTest {
    private val codeStyle = SpanStyle(fontFamily = FontFamily.Monospace)

    private fun build(
        vararg blocks: MarkdownBlockFfi,
        maxLength: Int = 200,
    ): AnnotatedString = build(blocks.toList(), maxLength)

    private fun build(
        blocks: List<MarkdownBlockFfi>,
        maxLength: Int = 200,
    ): AnnotatedString {
        val document = mdDoc(blocks)
        val annotated = markdownDocumentToPreviewAnnotatedString(document, codeStyle, maxLength)
        assertEquals(
            "Plain notifications and styled rows must agree",
            annotated.text,
            markdownDocumentToPreviewText(document, maxLength),
        )
        return annotated
    }

    @Test fun emptyDocumentFlattensToEmptyString() {
        assertEquals("", build().text)
    }

    @Test fun deeplyNestedEmptyInlinesDoNotOverflowTheStack() {
        // #156 (inline arm): nested emphasis with no leaf text never spends the
        // length budget, so the inline depth cap is the only bound. Far past the
        // cap; must return, not StackOverflowError.
        var inline: MarkdownInlineFfi = mdText("x")
        repeat(10_000) { inline = mdEmph(inline) }
        val annotated = build(mdParagraph(inline))
        // Capped before reaching the innermost text; the point is it returns.
        assertEquals("", annotated.text)
    }

    @Test fun deeplyNestedEmptyQuotesDoNotOverflowTheStack() {
        // #156: a peer-crafted message of thousands of nested, empty block
        // quotes never spends the length budget, so the structural depth cap
        // is the only thing bounding the recursion. Far deeper than the cap;
        // must return, not StackOverflowError.
        var block: MarkdownBlockFfi = mdParagraph("deep")
        repeat(10_000) { block = mdQuote(block) }
        val annotated = build(block)
        // Capped before reaching the innermost paragraph — the point is that it
        // returns at all rather than crashing.
        assertEquals("", annotated.text)
    }

    @Test fun blocksJoinWithASingleSpace() {
        val annotated = build(mdHeading(2u, "Title"), mdParagraph("first"), mdParagraph("second"))
        assertEquals("Title first second", annotated.text)
    }

    @Test fun previewStripsUnsafeBidiAndInvisibleControls() {
        val annotated =
            build(
                mdParagraph(
                    mdText("pay\u202Ecod.exe\u200B"),
                    MarkdownInlineFfi.SoftBreak,
                    mdCode("sha\u2066-256"),
                ),
                mdCodeBlock("https://example.com/\u202Egpj.exe"),
            )
        assertEquals("paycod.exe sha-256 https://example.com/gpj.exe", annotated.text)
    }

    @Test fun thematicBreakContributesNothing() {
        val annotated = build(mdParagraph("above"), MarkdownBlockFfi.ThematicBreak, mdParagraph("below"))
        assertEquals("above below", annotated.text)
    }

    @Test fun inlineStylesSurviveFlattening() {
        val annotated =
            build(
                mdParagraph(
                    mdStrong("bold"),
                    mdText(" "),
                    mdEmph("italic"),
                    mdText(" "),
                    mdStrike("gone"),
                    mdText(" "),
                    mdCode("ls"),
                ),
            )
        assertEquals("bold italic gone ls", annotated.text)
        val bold = annotated.spanStyles.first { it.item.fontWeight == FontWeight.Bold }
        assertEquals(0, bold.start)
        assertEquals(4, bold.end)
        val italic = annotated.spanStyles.first { it.item.fontStyle == FontStyle.Italic }
        assertEquals(5, italic.start)
        assertEquals(11, italic.end)
        val struck = annotated.spanStyles.first { it.item.textDecoration == TextDecoration.LineThrough }
        assertEquals(12, struck.start)
        assertEquals(16, struck.end)
        val code = annotated.spanStyles.first { it.item.fontFamily == FontFamily.Monospace }
        assertEquals(17, code.start)
        assertEquals(19, code.end)
    }

    @Test fun lineBreaksFlattenToSpaces() {
        val annotated =
            build(
                mdParagraph(
                    mdText("one"),
                    MarkdownInlineFfi.SoftBreak,
                    mdText("two"),
                    MarkdownInlineFfi.HardBreak,
                    mdText("three"),
                ),
            )
        assertEquals("one two three", annotated.text)
    }

    @Test fun codeBlockContentIsCodeStyledOnOneLine() {
        val annotated = build(mdParagraph("look:"), mdCodeBlock("fun main() {\n    hi()\n}\n", info = "kotlin"))
        assertEquals("look: fun main() { hi() }", annotated.text)
        val code = annotated.spanStyles.single()
        assertEquals(FontFamily.Monospace, code.item.fontFamily)
        assertEquals("look: ".length, code.start)
        assertEquals(annotated.length, code.end)
    }

    @Test fun linksRenderAsPlainUnannotatedText() {
        val annotated =
            build(
                mdParagraph(
                    mdLink("https://example.com/page", "example"),
                    mdText(" "),
                    mdAutolink("https://example.com"),
                ),
            )
        assertEquals("example https://example.com", annotated.text)
        assertTrue(annotated.getLinkAnnotations(0, annotated.length).isEmpty())
        // No underline / link styling either: the visible text is plain.
        assertTrue(annotated.spanStyles.isEmpty())
    }

    @Test fun imageRendersItsAltTextPlain() {
        val annotated = build(mdParagraph(mdImage("https://example.com/cat.png", alt = "a cat")))
        assertEquals("a cat", annotated.text)
        assertTrue(annotated.getLinkAnnotations(0, annotated.length).isEmpty())
        assertTrue(annotated.spanStyles.isEmpty())
    }

    @Test fun quoteListAndTableContentsFlattenInOrder() {
        val annotated =
            build(
                mdQuote(mdParagraph("quoted")),
                mdBulletList(
                    mdListItem(mdParagraph("alpha")),
                    mdListItem(mdParagraph("beta"), checked = true),
                ),
                mdTable(
                    header = listOf(mdCell("h1"), mdCell("h2")),
                    rows = listOf(listOf(mdCell("c1"), mdCell("c2"))),
                ),
            )
        assertEquals("quoted alpha beta h1 h2 c1 c2", annotated.text)
    }

    @Test fun mentionsInPreviewsShowNamesOrShortenedBech32ButStayInert() {
        val knownNpub = "npub1" + "q".repeat(58)
        val unknownNpub = "npub1" + "z".repeat(58)
        val nevent = "nevent1" + "q".repeat(60)
        val annotated =
            markdownDocumentToPreviewAnnotatedString(
                document =
                    mdParagraphDoc(
                        mdMention(knownNpub),
                        mdText(" "),
                        mdMention(unknownNpub),
                        mdText(" "),
                        mdNostrUri(nevent, MarkdownNostrHrpFfi.NEVENT),
                    ),
                codeStyle = codeStyle,
                mentionDisplayName = { bech32 -> "Alice".takeIf { bech32 == knownNpub } },
            )
        assertEquals("@Alice @npub1zzzzzzz…zzzzzz nevent1qqqqq…qqqqqq", annotated.text)
        // Previews never carry tap targets — not even for profile entities.
        assertTrue(annotated.getLinkAnnotations(0, annotated.length).isEmpty())
    }

    @Test fun documentMentionCollectorFindsNestedMentionsOnly() {
        val npub = "npub1" + "q".repeat(58)
        val note = "note1" + "q".repeat(58)
        val document = mdDoc(mdQuote(mdParagraph(mdEmph(mdMention(npub)), mdNostrUri(note))))
        assertEquals(setOf(npub), markdownDocumentMentionBech32s(document))
    }

    /** The production document collector cannot hydrate semantic mentions beyond its visible inline budget. */
    @Test fun nestedDocumentMentionCollectorStopsAtInlineBreadthCap() {
        val npub = "npub1" + "q".repeat(58)
        val inlines = List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { mdText("") } + mdMention(npub)
        assertEquals(emptySet<String>(), markdownDocumentMentionBech32s(mdDoc(mdParagraph(inlines))))
    }

    @Test fun siblingRenderListIsCappedAndReportsElision() {
        val blocks = List(MARKDOWN_MAX_CONTAINER_SIBLINGS + 2) { mdParagraph("block-$it") }
        val visible = markdownVisibleSiblings(blocks)
        assertEquals(MARKDOWN_MAX_CONTAINER_SIBLINGS, visible.size)
        assertEquals(mdParagraph("block-0"), visible.first())
        assertEquals(mdParagraph("block-${MARKDOWN_MAX_CONTAINER_SIBLINGS - 1}"), visible.last())
        assertTrue(markdownSiblingsElided(blocks))
        assertFalse(markdownSiblingsElided(blocks.take(MARKDOWN_MAX_CONTAINER_SIBLINGS)))
    }

    @Test fun topLevelMentionCollectorStopsAtBreadthCap() {
        val npub = "npub1" + "q".repeat(58)
        val document =
            mdDoc(
                List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { MarkdownBlockFfi.ThematicBreak } + mdParagraph(mdMention(npub)),
            )
        assertEquals(emptySet<String>(), markdownDocumentMentionBech32s(document))
    }

    @Test fun nestedMentionCollectorStopsAtContainerBreadthCap() {
        val npub = "npub1" + "q".repeat(58)
        val mentionParagraph = mdParagraph(mdMention(npub))
        val document =
            mdDoc(
                mdQuote(List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { MarkdownBlockFfi.ThematicBreak } + mentionParagraph),
                mdBulletList(
                    List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { mdListItem(MarkdownBlockFfi.ThematicBreak) } +
                        mdListItem(mentionParagraph),
                ),
                mdTable(
                    header = listOf(mdCell("header")),
                    rows =
                        List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { listOf(mdCell("row-$it")) } +
                            listOf(listOf(mdCell(mdMention(npub)))),
                ),
            )
        assertEquals(emptySet<String>(), markdownDocumentMentionBech32s(document))
    }

    @Test fun tableWindowCapsColumnsAndTotalArea() {
        val table =
            markdownVisibleTable(
                header = List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { "header-$it" },
                rows =
                    List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { row ->
                        List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { column -> "$row-$column" }
                    },
            )
        val visibleCellCount = table.header.cells.size + table.rows.sumOf { it.cells.size }
        assertEquals(MARKDOWN_MAX_TABLE_COLUMNS, table.header.cells.size)
        assertTrue(table.header.cellsElided)
        assertTrue(table.rows.all { it.cells.size <= MARKDOWN_MAX_TABLE_COLUMNS })
        assertTrue(visibleCellCount <= MARKDOWN_MAX_TABLE_CELLS)
        assertTrue(table.rowsElided)
    }

    @Test fun tableMentionCollectorStopsAtSharedAreaCap() {
        val npub = "npub1" + "z".repeat(58)
        val document =
            mdDoc(
                mdTable(
                    header = List(MARKDOWN_MAX_TABLE_COLUMNS) { mdCell("") },
                    rows =
                        List(MARKDOWN_MAX_TABLE_CELLS / MARKDOWN_MAX_TABLE_COLUMNS) {
                            List(MARKDOWN_MAX_TABLE_COLUMNS) { mdCell("") }
                        } + listOf(listOf(mdCell(mdMention(npub)))),
                ),
            )
        assertEquals(emptySet<String>(), markdownDocumentMentionBech32s(document))
    }

    @Test fun previewStopsAtTopLevelBreadthCapWhenBlocksDoNotSpendLength() {
        val annotated =
            build(
                List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { MarkdownBlockFfi.ThematicBreak } + mdParagraph("never reached"),
            )
        assertEquals("", annotated.text)
    }

    @Test fun previewInlineWalkStopsAtBreadthCapEvenWhenSiblingsAreEmpty() {
        val annotated =
            build(
                mdParagraph(List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { mdEmph() } + mdText("never reached")),
            )
        assertEquals("", annotated.text)
    }

    @Test fun previewStopsAtNestedBreadthCapWhenBlocksDoNotSpendLength() {
        val annotated =
            build(
                mdQuote(
                    List(MARKDOWN_MAX_CONTAINER_SIBLINGS) { MarkdownBlockFfi.ThematicBreak } +
                        mdParagraph("never reached"),
                ),
            )
        assertEquals("", annotated.text)
    }

    @Test fun outputIsCappedAtMaxLength() {
        val annotated = build(mdParagraph("x".repeat(500)), maxLength = 200)
        assertEquals(200, annotated.length)
    }

    @Test fun capBacksOffInsteadOfSplittingSupplementaryPlaneCharacter() {
        val annotated = build(mdParagraph("x".repeat(199) + "😀tail"), maxLength = 200)
        assertEquals(199, annotated.length)
        assertEquals("x".repeat(199), annotated.text)
    }

    @Test fun capDoesNotLeaveSeparatorWhenNextBlockStartsWithUnsplittableCharacter() {
        val annotated = build(mdParagraph("x".repeat(198)), mdParagraph("😀tail"), maxLength = 200)
        assertEquals(198, annotated.length)
        assertEquals("x".repeat(198), annotated.text)
    }

    @Test fun capAppliesWithinASingleOversizedBlock() {
        val annotated = build(mdParagraph(mdText("a".repeat(150)), mdText("b".repeat(150))), maxLength = 200)
        assertEquals(200, annotated.length)
        assertEquals("a".repeat(150) + "b".repeat(50), annotated.text)
    }

    @Test fun giantCodeBlockCapsAtMaxLength() {
        val annotated = build(mdCodeBlock("x".repeat(100_000)), maxLength = 200)
        assertEquals(200, annotated.length)
        assertEquals(
            FontFamily.Monospace,
            annotated.spanStyles
                .single()
                .item.fontFamily,
        )
    }

    @Test fun capStopsWalkingLaterBlocks() {
        val annotated = build(mdParagraph("a".repeat(250)), mdParagraph("never seen"), maxLength = 200)
        assertEquals(200, annotated.length)
        assertTrue(annotated.text.all { it == 'a' })
    }
}
