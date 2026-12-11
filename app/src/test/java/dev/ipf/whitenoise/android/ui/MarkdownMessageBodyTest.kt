package dev.ipf.whitenoise.android.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import dev.ipf.marmotkit.MarkdownAlignmentFfi
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownCodeBlockKindFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownListItemFfi
import dev.ipf.marmotkit.MarkdownListKindFfi
import dev.ipf.marmotkit.MarkdownTableCellFfi
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageSearchHighlight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MarkdownMessageBodyTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun paragraph(text: String) = MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text(text)))

    private fun tableCell(text: String) = MarkdownTableCellFfi(listOf(MarkdownInlineFfi.Text(text)))

    private fun render(blocks: List<MarkdownBlockFfi>) {
        composeRule.setUiOtherContent {
            MarkdownMessageBody(
                MarkdownDocumentFfi(blocks = blocks, truncated = false, blankLinesBefore = ByteArray(0)),
            )
        }
        composeRule.waitForIdle()
    }

    @Test fun codeAndMathBlocksStripUnsafeCharactersAndTrimParserTrailingNewline() {
        render(
            listOf(
                MarkdownBlockFfi.CodeBlock(
                    kind = MarkdownCodeBlockKindFfi.FENCED,
                    info = "kotlin",
                    content = "pay\u202Ecod.exe\nline 2\n",
                ),
                MarkdownBlockFfi.MathBlock("x\u2066 + y\n"),
            ),
        )
        composeRule.onAllNodesWithText("paycod.exe\nline 2").assertCountEquals(1)
        composeRule.onAllNodesWithText("pay\u202Ecod.exe\nline 2\n").assertCountEquals(0)
        composeRule.onAllNodesWithText("x + y").assertCountEquals(1)
        composeRule.onAllNodesWithText("x\u2066 + y\n").assertCountEquals(0)
    }

    @Test fun messageBodyCapsTopLevelRenderedBlocks() {
        render(List(MARKDOWN_MAX_CONTAINER_SIBLINGS + 2) { paragraph("block-$it") })
        composeRule.onAllNodesWithText("block-0").assertCountEquals(1)
        composeRule.onAllNodesWithText("block-${MARKDOWN_MAX_CONTAINER_SIBLINGS - 1}").assertCountEquals(1)
        composeRule.onAllNodesWithText("block-$MARKDOWN_MAX_CONTAINER_SIBLINGS").assertCountEquals(0)
        composeRule.onAllNodesWithText("…").assertCountEquals(1)
    }

    @Test fun messageBodyCapsBlockQuoteChildren() {
        render(
            listOf(
                MarkdownBlockFfi.BlockQuote(
                    List(MARKDOWN_MAX_CONTAINER_SIBLINGS + 2) { paragraph("quote-$it") },
                    blankLinesBefore = ByteArray(0),
                ),
            ),
        )
        composeRule.onAllNodesWithText("quote-0").assertCountEquals(1)
        composeRule.onAllNodesWithText("quote-${MARKDOWN_MAX_CONTAINER_SIBLINGS - 1}").assertCountEquals(1)
        composeRule.onAllNodesWithText("quote-$MARKDOWN_MAX_CONTAINER_SIBLINGS").assertCountEquals(0)
        composeRule.onAllNodesWithText("…").assertCountEquals(1)
    }

    @Test fun messageBodyCapsListItems() {
        render(
            listOf(
                MarkdownBlockFfi.ListBlock(
                    kind = MarkdownListKindFfi.Bullet(marker = "-"),
                    tight = true,
                    items =
                        List(MARKDOWN_MAX_CONTAINER_SIBLINGS + 2) { index ->
                            MarkdownListItemFfi(
                                blocks = listOf(paragraph("item-$index")),
                                checked = null,
                                blankLinesBefore = ByteArray(0),
                            )
                        },
                ),
            ),
        )
        composeRule.onAllNodesWithText("item-0").assertCountEquals(1)
        composeRule.onAllNodesWithText("item-${MARKDOWN_MAX_CONTAINER_SIBLINGS - 1}").assertCountEquals(1)
        composeRule.onAllNodesWithText("item-$MARKDOWN_MAX_CONTAINER_SIBLINGS").assertCountEquals(0)
        composeRule.onAllNodesWithText("…").assertCountEquals(1)
    }

    private fun table(rows: List<List<MarkdownTableCellFfi>>) =
        MarkdownBlockFfi.Table(
            alignments = listOf(MarkdownAlignmentFfi.NONE),
            header = listOf(tableCell("header")),
            rows = rows,
        )

    @Test fun headerWithNoBodyRowsRendersNoRuleAtAll() {
        render(listOf(table(rows = emptyList())))
        // A rule under the header would separate nothing.
        composeRule.onAllNodesWithTag(MARKDOWN_TABLE_DIVIDER_TAG).assertCountEquals(0)
    }

    @Test fun aWideHeaderStillLeavesBudgetForBodyRowsSoTheRuleRemains() {
        render(
            listOf(
                MarkdownBlockFfi.Table(
                    alignments = List(MARKDOWN_MAX_TABLE_COLUMNS) { MarkdownAlignmentFfi.NONE },
                    header = List(MARKDOWN_MAX_TABLE_CELLS + 1) { tableCell("header-$it") },
                    rows = listOf(listOf(tableCell("alpha"))),
                ),
            ),
        )
        // markdownVisibleTable caps each row at MARKDOWN_MAX_TABLE_COLUMNS, so a
        // header can never consume the whole cell budget and starve the body.
        composeRule.onAllNodesWithTag(MARKDOWN_TABLE_DIVIDER_TAG).assertCountEquals(1)
    }

    @Test fun singleBodyRowKeepsOnlyTheHeaderRuleWithNoTrailingRule() {
        render(listOf(table(listOf(listOf(tableCell("alpha"))))))
        composeRule.onAllNodesWithTag(MARKDOWN_TABLE_DIVIDER_TAG).assertCountEquals(1)
    }

    @Test fun threeBodyRowsSeparateTheHeaderAndEachAdjacentPair() {
        render(listOf(table(listOf(listOf(tableCell("alpha")), listOf(tableCell("beta")), listOf(tableCell("gamma"))))))
        // One rule under the header plus one between each body-row pair.
        composeRule.onAllNodesWithTag(MARKDOWN_TABLE_DIVIDER_TAG).assertCountEquals(3)
    }

    @Test fun wrappedRowContentTakesOneRuleForTheWholeRowNotOnePerLine() {
        render(listOf(table(listOf(listOf(tableCell("wrapped\nsecond line\nthird line")), listOf(tableCell("beta"))))))
        composeRule.onAllNodesWithTag(MARKDOWN_TABLE_DIVIDER_TAG).assertCountEquals(2)
    }

    @Test fun emptyCellsStillSeparateAdjacentRows() {
        render(listOf(table(listOf(listOf(tableCell("")), listOf(tableCell("beta"))))))
        composeRule.onAllNodesWithTag(MARKDOWN_TABLE_DIVIDER_TAG).assertCountEquals(2)
    }

    @Test fun truncatedTableKeepsTheElisionMarkerWithoutAnOrphanRule() {
        render(
            listOf(
                MarkdownBlockFfi.Table(
                    alignments = listOf(MarkdownAlignmentFfi.NONE),
                    header = listOf(tableCell("header")),
                    rows = List(MARKDOWN_MAX_CONTAINER_SIBLINGS + 2) { listOf(tableCell("row-$it")) },
                ),
            ),
        )
        // Header rule plus one between each visible body-row pair, and none
        // before the elision marker, which is not itself a row.
        val visibleRows = MARKDOWN_MAX_TABLE_CELLS - 1
        composeRule.onAllNodesWithTag(MARKDOWN_TABLE_DIVIDER_TAG).assertCountEquals(visibleRows)
        composeRule.onAllNodesWithText("…").assertCountEquals(1)
    }

    @Test fun messageBodyCapsTableRows() {
        render(
            listOf(
                MarkdownBlockFfi.Table(
                    alignments = listOf(MarkdownAlignmentFfi.NONE),
                    header = listOf(tableCell("header")),
                    rows = List(MARKDOWN_MAX_CONTAINER_SIBLINGS + 2) { listOf(tableCell("row-$it")) },
                ),
            ),
        )
        composeRule.onAllNodesWithText("row-0").assertCountEquals(1)
        // The header and body share one area budget, so the one-cell header
        // leaves room for 255 one-cell body rows.
        composeRule.onAllNodesWithText("row-${MARKDOWN_MAX_TABLE_CELLS - 2}").assertCountEquals(1)
        composeRule.onAllNodesWithText("row-${MARKDOWN_MAX_TABLE_CELLS - 1}").assertCountEquals(0)
        composeRule.onAllNodesWithText("…").assertCountEquals(1)
    }

    @Test fun messageBodyCapsWideTableRows() {
        render(
            listOf(
                MarkdownBlockFfi.Table(
                    alignments = List(MARKDOWN_MAX_TABLE_COLUMNS + 2) { MarkdownAlignmentFfi.NONE },
                    header = listOf(tableCell("header")),
                    rows = listOf(List(MARKDOWN_MAX_TABLE_COLUMNS + 2) { tableCell("column-$it") }),
                ),
            ),
        )
        composeRule.onAllNodesWithText("column-${MARKDOWN_MAX_TABLE_COLUMNS - 1}").assertCountEquals(1)
        composeRule.onAllNodesWithText("column-$MARKDOWN_MAX_TABLE_COLUMNS").assertCountEquals(0)
        composeRule.onAllNodesWithText("…").assertCountEquals(1)
    }

    /** A short label column keeps its text width while the paragraph column takes the rest (#3562). */
    @Test fun shortTableColumnYieldsTheRemainingWidthToTheParagraphColumn() {
        val paragraph = "A paragraph long enough to wrap inside the message body at any ordinary phone width."
        render(
            listOf(
                MarkdownBlockFfi.Table(
                    alignments = listOf(MarkdownAlignmentFfi.NONE, MarkdownAlignmentFfi.NONE),
                    header = listOf(tableCell("ID"), tableCell("Description")),
                    rows = listOf(listOf(tableCell("A"), tableCell(paragraph))),
                ),
            ),
        )
        val id = cellBounds("ID")
        val description = cellBounds("Description")
        assertTrue(id.width * 2 < description.width)
        assertEquals(id.width, cellBounds("A").width, 1f)
        assertEquals(description.left, cellBounds(paragraph).left, 1f)
    }

    /** A wider later body cell widens its column for the header and every earlier row. */
    @Test fun aWiderLaterBodyCellSetsTheSharedColumnWidth() {
        render(
            listOf(
                MarkdownBlockFfi.Table(
                    alignments = listOf(MarkdownAlignmentFfi.NONE, MarkdownAlignmentFfi.NONE),
                    header = listOf(tableCell("K"), tableCell("V")),
                    rows =
                        listOf(
                            listOf(tableCell("k1"), tableCell("v1")),
                            listOf(tableCell("a wide key"), tableCell("v2")),
                        ),
                ),
            ),
        )
        val wide = cellBounds("a wide key")
        listOf("K", "k1").forEach { text ->
            assertEquals(wide.left, cellBounds(text).left, 1f)
            assertEquals(wide.width, cellBounds(text).width, 1f)
        }
        assertEquals(cellBounds("V").left, cellBounds("v2").left, 1f)
        assertTrue(wide.width > cellBounds("V").width)
    }

    /** Root bounds of the table cell leaf showing exactly [text]. */
    private fun cellBounds(text: String) = cellNode(text).boundsInRoot

    /** The unmerged semantics node of the table cell leaf showing exactly [text]. */
    private fun cellNode(text: String) = composeRule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()

    private val document =
        MarkdownDocumentFfi(
            listOf(
                MarkdownBlockFfi.Paragraph(
                    listOf(
                        MarkdownInlineFfi.Text("needle in the text "),
                        MarkdownInlineFfi.Autolink(
                            "https://example.com",
                            MarkdownAutolinkKindFfi.URI,
                            MarkdownLinkDestinationKindFfi.WEB,
                        ),
                    ),
                ),
            ),
            false,
            byteArrayOf(0),
        )

    @Test fun idleLeafComposesOnceAndStillReportsItsLayout() {
        val selectable = mutableMapOf<Any, TextLayoutResult?>()
        val links = mutableMapOf<Any, TextLayoutResult?>()
        val shown = mutableStateOf(true)
        val runs =
            countComposableRuns(LEAF) {
                composeRule.setUiOtherContent {
                    if (shown.value) {
                        MarkdownMessageBody(
                            document,
                            onSelectableTextLayoutChanged = { key, layout, _ -> selectable[key] = layout },
                            onLinkTextLayoutChanged = { key, _, layout, _ -> links[key] = layout },
                        )
                    }
                }
                composeRule.waitForIdle()
            }
        assertEquals("measuring the leaf must not recompose it", 1, runs)
        // Selection seeding and link hit testing still receive the measured layout.
        assertNotNull(selectable.values.single())
        assertNotNull(links.values.single())
        composeRule.runOnIdle { shown.value = false }
        composeRule.waitForIdle()
        assertNull("a disposed leaf clears its selection layout", selectable.values.single())
        assertNull("a disposed leaf clears its link layout", links.values.single())
    }

    @Test fun searchMatchStillRecomposesWithTheMeasuredLayout() {
        val runs =
            countComposableRuns(LEAF) {
                composeRule.setUiOtherContent {
                    MarkdownMessageBody(document, searchHighlight = MessageSearchHighlight("needle", Color.Yellow))
                }
                composeRule.waitForIdle()
            }
        assertTrue("a marked leaf reads its layout to paint the match", runs >= 2)
    }

    /** External markdown links always require CATEGORY_BROWSABLE so internal activities cannot claim them. */
    @Test fun openMarkdownLinkSetsBrowsableCategory() {
        val recordingContext = RecordingLinkContext(RuntimeEnvironment.getApplication())

        openMarkdownLink(recordingContext, "https://example.com/path")
        openMarkdownLink(recordingContext, "mailto:support@example.com")

        val launched = recordingContext.launched
        assertEquals(2, launched.size)
        launched.forEach { intent ->
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
        }
        assertEquals("https://example.com/path", launched[0].data?.toString())
        assertEquals("mailto:support@example.com", launched[1].data?.toString())
    }

    private class RecordingLinkContext(
        base: Context,
    ) : ContextWrapper(base) {
        val launched = mutableListOf<Intent>()

        override fun startActivity(intent: Intent) {
            launched += intent
        }
    }

    private companion object {
        const val LEAF = "MarkdownBodyText"
    }
}
