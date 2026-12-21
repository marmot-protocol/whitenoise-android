package dev.ipf.whitenoise.android.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarkdownAlignmentFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownCodeBlockKindFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi
import dev.ipf.marmotkit.MarkdownListItemFfi
import dev.ipf.marmotkit.MarkdownListKindFfi
import dev.ipf.marmotkit.MarkdownTableCellFfi
import dev.ipf.whitenoise.android.ui.common.boundedIntrinsicWidth
import dev.ipf.whitenoise.android.ui.conversation.messages.BubbleCollapsibleFooterLayout
import dev.ipf.whitenoise.android.ui.conversation.messages.MESSAGE_COLLAPSE_LINE_LIMIT
import dev.ipf.whitenoise.android.ui.conversation.messages.SwipeTestBubbleHost
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleColumnTestTag
import dev.ipf.whitenoise.android.ui.conversation.messages.swipeTestSurface
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Verifies collapsed Markdown block budgeting across composition counts, visual/layout invariants,
 * edge cases, production bubble expand/collapse round-trips, and before-vs-after benchmarks (#5660).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w400dp-h2400dp-mdpi")
class MarkdownCollapsedBudgetTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A collapsed 200-paragraph document composes only the budgeted prefix and always shows Read more. */
    @Test fun collapsed200ParagraphsComposesBoundedPrefixAndExpandsToAll() {
        val doc = paragraphDocument(200)
        var collapsed by mutableStateOf(true)
        val measuredLeaves = LinkedHashSet<Any>()
        composeRule.setContent {
            WhiteNoiseTheme {
                val cap = collapseCapDp()
                val cut = rememberMarkdownCollapsedCut(doc, cap.takeIf { collapsed }, emptySet())
                Column(Modifier.width(300.dp).verticalScroll(rememberScrollState())) {
                    if (collapsed) {
                        BubbleCollapsibleFooterLayout(
                            maxBodyHeight = cap,
                            readMore = { Text("Read more", Modifier.testTag(READ_MORE_TAG)) },
                            footer = { Text("12:00") },
                            forceCollapsed = cut,
                        ) {
                            MarkdownMessageBody(
                                document = doc,
                                collapsedMaxBodyHeight = cap,
                                onSelectableTextLayoutChanged = { leaf, layout, _ ->
                                    if (layout != null) measuredLeaves += leaf else measuredLeaves -= leaf
                                },
                            )
                        }
                    } else {
                        MarkdownMessageBody(
                            document = doc,
                            onSelectableTextLayoutChanged = { leaf, layout, _ ->
                                if (layout != null) measuredLeaves += leaf else measuredLeaves -= leaf
                            },
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val collapsedCount = measuredLeaves.size
        assertTrue("Expected 35..50 composed blocks, got $collapsedCount", collapsedCount in 35..50)
        composeRule.onNodeWithTag(READ_MORE_TAG).performScrollTo().assertIsDisplayed()
        composeRule.onAllNodesWithText("Paragraph 0").assertCountEquals(1)
        composeRule.onAllNodesWithText("Paragraph 199").assertCountEquals(0)

        composeRule.runOnIdle { collapsed = false }
        composeRule.waitForIdle()
        assertEquals("Expanding must compose all 200 paragraphs", 200, measuredLeaves.size)
        composeRule.onAllNodesWithText("Paragraph 199").assertCountEquals(1)
    }

    /** A document exceeding 256 siblings omits the DoS ellipsis while collapsed and restores it on expand. */
    @Test fun collapsedDocumentOverSiblingCapHidesElisionUntilExpanded() {
        val doc = paragraphDocument(MARKDOWN_MAX_CONTAINER_SIBLINGS + 10)
        var collapsed by mutableStateOf(true)
        composeRule.setContent {
            WhiteNoiseTheme {
                MarkdownMessageBody(document = doc, collapsedMaxBodyHeight = collapseCapDp().takeIf { collapsed })
            }
        }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText("…").assertCountEquals(0)
        composeRule.runOnIdle { collapsed = false }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText("…").assertCountEquals(1)
    }

    /** Messages at or below the 52-line height cap compose every block and never trigger Read more. */
    @Test fun boundaryAt52LinesDoesNotCollapseAnd53LinesDoes() {
        var activeDoc by mutableStateOf(singleParagraphWithLines(MESSAGE_COLLAPSE_LINE_LIMIT))
        composeRule.setContent {
            WhiteNoiseTheme {
                val cap = collapseCapDp()
                val cut = rememberMarkdownCollapsedCut(activeDoc, cap, emptySet())
                Column(Modifier.width(300.dp).verticalScroll(rememberScrollState())) {
                    BubbleCollapsibleFooterLayout(
                        maxBodyHeight = cap,
                        readMore = { Text("Read more", Modifier.testTag(READ_MORE_TAG)) },
                        footer = { Text("12:00") },
                        forceCollapsed = cut,
                    ) {
                        MarkdownMessageBody(document = activeDoc, collapsedMaxBodyHeight = cap)
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(READ_MORE_TAG).assertIsNotDisplayed()

        composeRule.runOnIdle { activeDoc = singleParagraphWithLines(MESSAGE_COLLAPSE_LINE_LIMIT + 1) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(READ_MORE_TAG).performScrollTo().assertIsDisplayed()
    }

    /** Fifty-five thematic breaks sit well under 52 lines and must never falsely collapse behind Read more. */
    @Test fun thematicBreaksUnderHeightCapNeverFalselyCollapse() {
        val doc = MarkdownDocumentFfi(List(55) { MarkdownBlockFfi.ThematicBreak }, false, ByteArray(0))
        var cutObserved = true
        composeRule.setContent {
            WhiteNoiseTheme {
                val cap = collapseCapDp()
                cutObserved = rememberMarkdownCollapsedCut(doc, cap, emptySet())
                Column(Modifier.width(300.dp).verticalScroll(rememberScrollState())) {
                    BubbleCollapsibleFooterLayout(
                        maxBodyHeight = cap,
                        readMore = { Text("Read more", Modifier.testTag(READ_MORE_TAG)) },
                        footer = { Text("12:00") },
                        forceCollapsed = cutObserved,
                    ) {
                        MarkdownMessageBody(document = doc, collapsedMaxBodyHeight = cap)
                    }
                }
            }
        }
        composeRule.waitForIdle()
        assertFalse("55 thematic breaks fit within 52 lines and must not be cut", cutObserved)
        composeRule.onNodeWithTag(READ_MORE_TAG).assertIsNotDisplayed()
    }

    /** Code fences and tables stop composing well below the sibling cap while showing Read more. */
    @Test fun codeFencesAndTablesBoundComposition() {
        val codeFencesDoc =
            MarkdownDocumentFfi(
                blocks =
                    List(80) { i ->
                        MarkdownBlockFfi.CodeBlock(
                            kind = MarkdownCodeBlockKindFfi.FENCED,
                            info = "kotlin",
                            content = (1..10).joinToString("\n") { "val fence_${i}_line_$it = $it" } + "\n",
                        )
                    },
                truncated = false,
                blankLinesBefore = ByteArray(0),
            )
        val tableDoc =
            MarkdownDocumentFfi(
                blocks =
                    List(40) { i ->
                        MarkdownBlockFfi.Table(
                            header = listOf(tableCell("H$i"), tableCell("Value")),
                            alignments = listOf(MarkdownAlignmentFfi.LEFT, MarkdownAlignmentFfi.RIGHT),
                            rows = List(10) { r -> listOf(tableCell("R${i}_$r"), tableCell("Cell $r")) },
                        )
                    },
                truncated = false,
                blankLinesBefore = ByteArray(0),
            )
        val harness = mountCollapsibleMarkdownHarness(codeFencesDoc)
        assertTrue("80x10-line code fences must be cut", harness.cutObserved)
        assertTrue("Expected 4..10 code leaves, got ${harness.leaves.size}", harness.leaves.size in 4..10)
        composeRule.onNodeWithTag(READ_MORE_TAG).performScrollTo().assertIsDisplayed()

        harness.switchDocument(tableDoc)
        assertTrue("40x10-row tables must be cut", harness.cutObserved)
        assertTrue("Expected 60..160 table leaves, got ${harness.leaves.size}", harness.leaves.size in 60..160)
        composeRule.onNodeWithTag(READ_MORE_TAG).performScrollTo().assertIsDisplayed()
    }

    /** A giant blockquote, a giant list, and a tall single paragraph all collapse cleanly. */
    @Test fun blockquoteListAndTallSingleBlockBoundComposition() {
        val quoteDoc =
            MarkdownDocumentFfi(
                blocks =
                    listOf(
                        MarkdownBlockFfi.BlockQuote(
                            blocks = List(200) { paragraph("Quote line $it") },
                            blankLinesBefore = ByteArray(0),
                        ),
                    ),
                truncated = false,
                blankLinesBefore = ByteArray(0),
            )
        val listDoc =
            MarkdownDocumentFfi(
                blocks =
                    listOf(
                        MarkdownBlockFfi.ListBlock(
                            kind = MarkdownListKindFfi.Bullet(marker = "-"),
                            tight = true,
                            items =
                                List(200) {
                                    MarkdownListItemFfi(
                                        blocks = listOf(paragraph("List item $it")),
                                        checked = null,
                                        blankLinesBefore = ByteArray(0),
                                    )
                                },
                        ),
                    ),
                truncated = false,
                blankLinesBefore = ByteArray(0),
            )
        val singleTallDoc = singleParagraphWithLines(120)

        val harness = mountCollapsibleMarkdownHarness(quoteDoc)
        assertTrue("200-paragraph blockquote must be cut", harness.cutObserved)
        assertTrue("Expected 35..50 quote leaves, got ${harness.leaves.size}", harness.leaves.size in 35..50)
        composeRule.onNodeWithTag(READ_MORE_TAG).performScrollTo().assertIsDisplayed()

        harness.switchDocument(listDoc)
        assertTrue("200-item list must be cut", harness.cutObserved)
        assertTrue("Expected 80..115 list leaves, got ${harness.leaves.size}", harness.leaves.size in 80..115)
        composeRule.onNodeWithTag(READ_MORE_TAG).performScrollTo().assertIsDisplayed()

        harness.switchDocument(singleTallDoc)
        assertEquals("Single tall paragraph composes 1 leaf", 1, harness.leaves.size)
        composeRule.onNodeWithTag(READ_MORE_TAG).performScrollTo().assertIsDisplayed()
    }

    /** Links, RTL direction, large font scale (2x), and reply intrinsic width measurement all hold under collapse. */
    @Test fun rtlLargeFontScaleLinksAndReplyIntrinsicWidthWorkWhenCollapsed() {
        val doc = rtlLinkedDocument(120)
        val measuredLeaves = LinkedHashSet<Any>()
        var measuredBodyHeight = 0
        var capPx = 0

        composeRule.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(density = 1f, fontScale = 2.0f),
                LocalLayoutDirection provides LayoutDirection.Rtl,
            ) {
                WhiteNoiseTheme {
                    val cap = collapseCapDp()
                    capPx = with(LocalDensity.current) { cap.roundToPx() }
                    val cut = rememberMarkdownCollapsedCut(doc, cap, emptySet())
                    Box(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                        Column(Modifier.boundedIntrinsicWidth(IntrinsicSize.Max)) {
                            BubbleCollapsibleFooterLayout(
                                maxBodyHeight = cap,
                                readMore = { Text("Read more", Modifier.testTag(READ_MORE_TAG)) },
                                footer = { Text("12:00") },
                                forceCollapsed = cut,
                            ) {
                                Box(Modifier.onSizeChanged { measuredBodyHeight = it.height }) {
                                    MarkdownMessageBody(
                                        document = doc,
                                        collapsedMaxBodyHeight = cap,
                                        onSelectableTextLayoutChanged = { leaf, layout, _ ->
                                            if (layout != null) measuredLeaves += leaf else measuredLeaves -= leaf
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        assertTrue("Expected 40..55 leaves at 2x scale, got ${measuredLeaves.size}", measuredLeaves.size in 40..55)
        assertTrue("Prefix height $measuredBodyHeight must exceed 2x cap $capPx", measuredBodyHeight > capPx)
        composeRule.onNodeWithTag(READ_MORE_TAG).performScrollTo().assertIsDisplayed()
    }

    /** forceCollapsed guarantees Read more appears with no blank gap even when content measures below cap. */
    @Test fun forceCollapsedShowsReadMoreWithoutBlankGapWhenContentIsShort() {
        var layoutHeight = 0
        var readMoreHeight = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                BubbleCollapsibleFooterLayout(
                    maxBodyHeight = 200.dp,
                    readMore = {
                        Text(
                            "Read more",
                            Modifier.testTag(READ_MORE_TAG).onSizeChanged { readMoreHeight = it.height },
                        )
                    },
                    footer = {},
                    forceCollapsed = true,
                    modifier = Modifier.onSizeChanged { layoutHeight = it.height },
                ) {
                    Spacer(Modifier.width(80.dp).height(24.dp))
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(READ_MORE_TAG).assertIsDisplayed()
        val expectedContentPx = with(composeRule.density) { 24.dp.roundToPx() }
        assertEquals(expectedContentPx + readMoreHeight, layoutHeight)
    }

    /** Multi-block `<details>` spanning the collapse boundary stays intact and never leaks raw `<details>` tags. */
    @Test fun multiBlockDetailsSpanningBoundaryRemainsGrouped() {
        val blocks = ArrayList<MarkdownBlockFfi>()
        repeat(39) { blocks += paragraph("Lead $it") }
        blocks += paragraph("<details><summary>Hidden section</summary>")
        repeat(30) { blocks += paragraph("Inside details $it") }
        blocks += paragraph("</details>")
        repeat(30) { blocks += paragraph("After details $it") }
        val doc = MarkdownDocumentFfi(blocks, false, ByteArray(0))

        composeRule.setContent {
            WhiteNoiseTheme {
                MarkdownMessageBody(document = doc, collapsedMaxBodyHeight = collapseCapDp())
            }
        }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText("Hidden section").assertCountEquals(1)
        composeRule.onAllNodesWithText("<details>", substring = true).assertCountEquals(0)
        composeRule.onAllNodesWithText("After details 29").assertCountEquals(0)
    }

    /** Production bubble bounds collapsed blocks, expands on Read more, and re-collapses on Show less. */
    @Test fun productionBubbleExpandsAndRecollapses200ParagraphMarkdown() {
        val fixture =
            swipeTestSurface(ApplicationProvider.getApplicationContext(), reacted = false, mine = false, media = false)
        val doc = paragraphDocument(200)
        val plaintext = (0 until 200).joinToString("\n\n") { "Paragraph $it" }
        val item =
            fixture.item.copy(
                record = fixture.item.record.copy(plaintext = plaintext, contentTokens = doc),
                projected = null,
            )
        var menuOpen by mutableStateOf(false)
        composeRule.setContent {
            SwipeTestBubbleHost(
                surface = fixture.copy(item = item),
                collapseLongMessages = true,
                isActionMenuOpen = menuOpen,
                onActionMenuOpenChange = { menuOpen = it },
            )
        }
        composeRule.waitForIdle()
        val collapsedNodes = countParagraphNodes()
        assertTrue("Expected 35..50 collapsed paragraphs, got $collapsedNodes", collapsedNodes in 35..50)

        val readMore = visibleReadMore()
        readMore.performClick()
        composeRule.waitForIdle()
        readMore.assertDoesNotExist()
        assertEquals("Expanded bubble must compose every paragraph", 200, countParagraphNodes())

        val bubbleTag = messageBubbleColumnTestTag(item.record.messageIdHex)
        composeRule.onNodeWithTag(bubbleTag, useUnmergedTree = true).performTouchInput { longClick() }
        composeRule.onNodeWithText("Show less").performClick()
        composeRule.waitForIdle()
        visibleReadMore().assertExists()
        val recollapsedNodes = countParagraphNodes()
        assertTrue("Expected 35..50 re-collapsed paragraphs, got $recollapsedNodes", recollapsedNodes in 35..50)
    }

    /** A reopened message restores both disclosure choices outside its collapsed preview. */
    @Test fun productionBubbleRestoresDisclosureChoicesBeyondCollapsedBudget() {
        val fixture =
            swipeTestSurface(ApplicationProvider.getApplicationContext(), reacted = false, mine = false, media = false)
        val lines =
            (0 until 60).map { "Paragraph $it" } +
                listOf("<details><summary>Tail disclosure</summary>", "Tail disclosure content", "</details>")
        val authoredOpen =
            MarkdownBlockFfi.Details(
                summary = listOf(MarkdownInlineFfi.Text("Initially open disclosure")),
                open = true,
                body = listOf(paragraph("Initially visible content")),
                blankLinesBefore = byteArrayOf(0),
            )
        val document = MarkdownDocumentFfi(lines.map(::paragraph) + authoredOpen, false, ByteArray(0))
        val item =
            fixture.item.copy(
                record = fixture.item.record.copy(plaintext = lines.joinToString("\n\n"), contentTokens = document),
                projected = null,
            )
        var menuOpen by mutableStateOf(false)
        composeRule.setContent {
            SwipeTestBubbleHost(
                surface = fixture.copy(item = item),
                collapseLongMessages = true,
                isActionMenuOpen = menuOpen,
                onActionMenuOpenChange = { menuOpen = it },
            )
        }
        val disclosure = composeRule.onNodeWithText("Tail disclosure")
        val content = composeRule.onNodeWithText("Tail disclosure content")
        val authoredOpenSummary = composeRule.onNodeWithText("Initially open disclosure")
        val authoredOpenContent = composeRule.onNodeWithText("Initially visible content")
        disclosure.assertDoesNotExist()
        authoredOpenSummary.assertDoesNotExist()
        visibleReadMore().performClick()
        authoredOpenContent.assertExists()
        authoredOpenSummary.performClick()
        authoredOpenContent.assertDoesNotExist()
        content.assertDoesNotExist()
        disclosure.performClick()
        content.assertExists()

        val bubbleTag = messageBubbleColumnTestTag(item.record.messageIdHex)
        composeRule.onNodeWithTag(bubbleTag, useUnmergedTree = true).performTouchInput { longClick() }
        composeRule.onNodeWithText("Show less").performClick()
        disclosure.assertDoesNotExist()
        authoredOpenSummary.assertDoesNotExist()
        visibleReadMore().performClick()
        disclosure.assertExists()
        content.assertExists()
        authoredOpenSummary.assertExists()
        authoredOpenContent.assertDoesNotExist()
    }

    /** Reopening an explicitly closed parent restores the nested disclosure's authored default. */
    @Test fun closingParentDisclosureResetsItsNestedDisclosure() {
        val nested =
            MarkdownBlockFfi.Details(
                summary = listOf(MarkdownInlineFfi.Text("Nested section")),
                open = false,
                body = listOf(paragraph("Nested content")),
                blankLinesBefore = byteArrayOf(0),
            )
        val parent =
            MarkdownBlockFfi.Details(
                summary = listOf(MarkdownInlineFfi.Text("Parent section")),
                open = false,
                body = listOf(nested),
                blankLinesBefore = byteArrayOf(0),
            )
        val document = MarkdownDocumentFfi(listOf(parent), false, byteArrayOf(0))
        composeRule.setContent { WhiteNoiseTheme { MarkdownMessageBody(document) } }

        val parentSummary = composeRule.onNodeWithText("Parent section")
        val nestedSummary = composeRule.onNodeWithText("Nested section")
        val nestedContent = composeRule.onNodeWithText("Nested content")
        parentSummary.performClick()
        nestedSummary.performClick()
        nestedContent.assertExists()
        parentSummary.performClick()
        nestedSummary.assertDoesNotExist()
        parentSummary.performClick()
        nestedSummary.assertExists()
        nestedContent.assertDoesNotExist()
    }

    private class CollapsibleHarness(
        val leaves: LinkedHashSet<Any>,
        private val setDoc: (MarkdownDocumentFfi) -> Unit,
        private val readCut: () -> Boolean,
        private val wait: () -> Unit,
    ) {
        val cutObserved: Boolean get() = readCut()

        /** Replaces the mounted document and waits for layout to settle. */
        fun switchDocument(doc: MarkdownDocumentFfi) {
            leaves.clear()
            setDoc(doc)
            wait()
        }
    }

    /** Mounts a reusable collapsible Markdown harness for switching edge-case documents cleanly. */
    private fun mountCollapsibleMarkdownHarness(initialDoc: MarkdownDocumentFfi): CollapsibleHarness {
        var activeDoc by mutableStateOf(initialDoc)
        val leaves = LinkedHashSet<Any>()
        var cutObserved = false
        composeRule.setContent {
            WhiteNoiseTheme {
                val cap = collapseCapDp()
                cutObserved = rememberMarkdownCollapsedCut(activeDoc, cap, emptySet())
                Column(Modifier.width(300.dp).verticalScroll(rememberScrollState())) {
                    BubbleCollapsibleFooterLayout(
                        maxBodyHeight = cap,
                        readMore = { Text("Read more", Modifier.testTag(READ_MORE_TAG)) },
                        footer = { Text("12:00") },
                        forceCollapsed = cutObserved,
                    ) {
                        MarkdownMessageBody(
                            document = activeDoc,
                            collapsedMaxBodyHeight = cap,
                            onSelectableTextLayoutChanged = { leaf, layout, _ ->
                                if (layout != null) leaves += leaf else leaves -= leaf
                            },
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        return CollapsibleHarness(
            leaves = leaves,
            setDoc = { doc -> composeRule.runOnIdle { activeDoc = doc } },
            readCut = { cutObserved },
            wait = { composeRule.waitForIdle() },
        )
    }

    /** Counts composed paragraph nodes currently present in the semantics tree. */
    private fun countParagraphNodes(): Int =
        composeRule
            .onAllNodes(hasText("Paragraph ", substring = true), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .size

    /** Matches production `BubbleBodyFooterAndRetry` cap derivation from `bodyLarge.lineHeight`. */
    @Composable
    private fun collapseCapDp(): Dp {
        val density = LocalDensity.current
        val bodyLarge = MaterialTheme.typography.bodyLarge
        val lineHeightPx = with(density) { bodyLarge.lineHeight.toPx() }
        return with(density) { (lineHeightPx * MESSAGE_COLLAPSE_LINE_LIMIT).toDp() }
    }

    /** Builds a Markdown document with [count] distinct single-line paragraphs. */
    private fun paragraphDocument(count: Int): MarkdownDocumentFfi =
        MarkdownDocumentFfi(
            blocks = List(count) { paragraph("Paragraph $it") },
            truncated = false,
            blankLinesBefore = ByteArray(0),
        )

    /** Builds a single-paragraph Markdown document with [lineCount] soft-break lines. */
    private fun singleParagraphWithLines(lineCount: Int): MarkdownDocumentFfi {
        val inlines = ArrayList<MarkdownInlineFfi>(lineCount * 2)
        repeat(lineCount) { i ->
            if (i > 0) inlines += MarkdownInlineFfi.SoftBreak
            inlines += MarkdownInlineFfi.Text("Line $i")
        }
        return MarkdownDocumentFfi(
            blocks = listOf(MarkdownBlockFfi.Paragraph(inlines)),
            truncated = false,
            blankLinesBefore = ByteArray(0),
        )
    }

    /** Builds an RTL Markdown document whose paragraphs each carry an external link. */
    private fun rtlLinkedDocument(count: Int): MarkdownDocumentFfi =
        MarkdownDocumentFfi(
            blocks =
                List(count) { i ->
                    MarkdownBlockFfi.Paragraph(
                        listOf(
                            MarkdownInlineFfi.Text("مرحبا $i "),
                            MarkdownInlineFfi.Link(
                                dest = "https://example.com/$i",
                                title = null,
                                children = listOf(MarkdownInlineFfi.Text("link-$i")),
                                classification = MarkdownLinkDestinationKindFfi.WEB,
                                verdict = MarkdownLinkVerdictFfi.External("https://example.com/$i", null, emptyList()),
                            ),
                        ),
                    )
                },
            truncated = false,
            blankLinesBefore = ByteArray(0),
        )

    /** Builds a single plain text paragraph block. */
    private fun paragraph(text: String) = MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text(text)))

    /** Builds a single plain text table cell. */
    private fun tableCell(text: String) = MarkdownTableCellFfi(listOf(MarkdownInlineFfi.Text(text)))

    /** Finds the visible Read more footer action while ignoring unplaced measurement nodes. */
    private fun visibleReadMore() =
        composeRule.onNode(
            hasText("Read more", ignoreCase = true) and
                SemanticsMatcher("visible footer action") { it.boundsInRoot.width > 0f },
        )

    private companion object {
        const val READ_MORE_TAG = "read-more-action"
    }
}
