package dev.ipf.whitenoise.android.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.MarkdownAlignmentFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownCodeBlockKindFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownListItemFfi
import dev.ipf.marmotkit.MarkdownListKindFfi
import dev.ipf.marmotkit.MarkdownTableCellFfi
import dev.ipf.whitenoise.android.ui.conversation.messages.BubbleCollapsibleFooterLayout
import dev.ipf.whitenoise.android.ui.conversation.messages.MESSAGE_COLLAPSE_LINE_LIMIT
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.system.measureNanoTime

/**
 * Verifies toggleable `<details>` disclosures, rendered-height lower bounds across themes/scales,
 * and before-vs-after collapsed Markdown composition benchmarks (#5660).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w400dp-h2400dp-mdpi")
class MarkdownCollapsedBudgetEdgeCasesTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Closing a default-open `<details>` reveals trailing prose and hides Read more; opening bounds its body. */
    @Test(timeout = 30_000)
    fun togglingNativeDetailsUpdatesVisibilityAndBoundsOpenedBody() {
        val openDoc = detailsWithTrailingDoc(open = true, summary = "Open disclosure", trailing = "Trailing after open")
        val closedDoc =
            detailsWithTrailingDoc(open = false, summary = "Closed disclosure", trailing = "Trailing after closed")

        var activeDoc by mutableStateOf(openDoc)
        val leaves = LinkedHashSet<Any>()
        composeRule.setContent {
            WhiteNoiseTheme {
                val cap = collapseCapDp()
                val cut = rememberMarkdownCollapsedCut(activeDoc, cap, emptySet())
                Column(Modifier.width(300.dp)) {
                    BubbleCollapsibleFooterLayout(
                        maxBodyHeight = cap,
                        readMore = { Text("Read more", Modifier.testTag(READ_MORE_TAG)) },
                        footer = { Text("12:00") },
                        forceCollapsed = cut,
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
        assertTrue("Open details body should be bounded, got ${leaves.size}", leaves.size in 35..55)
        composeRule.onNodeWithTag(READ_MORE_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("Open disclosure").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Trailing after open").assertIsDisplayed()
        composeRule.onNodeWithTag(READ_MORE_TAG).assertIsNotDisplayed()

        composeRule.runOnIdle {
            leaves.clear()
            activeDoc = closedDoc
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Trailing after closed").assertIsDisplayed()
        composeRule.onNodeWithTag(READ_MORE_TAG).assertIsNotDisplayed()
        composeRule.onNodeWithText("Closed disclosure").performClick()
        composeRule.waitForIdle()
        assertTrue("Opened details body must stay bounded, got ${leaves.size}", leaves.size in 35..55)
        composeRule.onNodeWithTag(READ_MORE_TAG).assertIsDisplayed()
    }

    /** Builds a document with a 100-paragraph native `<details>` followed by a trailing paragraph. */
    private fun detailsWithTrailingDoc(
        open: Boolean,
        summary: String,
        trailing: String,
    ): MarkdownDocumentFfi {
        val details =
            MarkdownBlockFfi.Details(
                open = open,
                summary = listOf(MarkdownInlineFfi.Text(summary)),
                body = List(100) { paragraph("Details body $it") },
                blankLinesBefore = ByteArray(0),
            )
        return MarkdownDocumentFfi(listOf(details, paragraph(trailing)), false, ByteArray(0))
    }

    /** Every block height lower bound stays <= actual rendered pixel height at 1.0x and 2.0x font scale. */
    @Test fun estimatedMinimumHeightsNeverExceedRenderedHeights() {
        val samples = buildHeightBoundSamples()
        var activeScale by mutableStateOf(1.0f)
        val measured = LinkedHashMap<String, Int>()
        val estimated = LinkedHashMap<String, Int>()
        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(density = 1f, fontScale = activeScale)) {
                WhiteNoiseTheme {
                    val budget = checkNotNull(rememberMarkdownCollapseBudget(collapseCapDp()))
                    key(activeScale) {
                        Column(Modifier.width(300.dp).verticalScroll(rememberScrollState())) {
                            samples.forEach { (name, block) ->
                                val doc = MarkdownDocumentFfi(listOf(block), false, ByteArray(0))
                                estimated[name] =
                                    renderGroupMinHeightPx(
                                        MarkdownRenderGroup.Plain(block),
                                        0,
                                        budget,
                                        Int.MAX_VALUE / 4,
                                    )
                                Box(Modifier.onSizeChanged { measured[name] = it.height }) {
                                    MarkdownMessageBody(document = doc)
                                }
                            }
                        }
                    }
                }
            }
        }
        listOf(1.0f, 2.0f).forEachIndexed { index, scale ->
            if (index > 0) {
                composeRule.runOnIdle {
                    measured.clear()
                    estimated.clear()
                    activeScale = scale
                }
            }
            composeRule.waitForIdle()
            samples.forEach { (name, _) ->
                val est = checkNotNull(estimated[name])
                val actual = checkNotNull(measured[name])
                assertTrue("At ${scale}x, $name estimated $est px > actual $actual px", actual >= est)
            }
        }
    }

    /**
     * Before-vs-after benchmark measuring exact composed block count, measured child count, and
     * fresh composition+layout time across 100-block and 256-block collapsed vs expanded documents.
     */
    @Test fun benchmarkBeforeVsAfterCollapsed100And256Blocks() {
        val doc100 = paragraphDocument(100)
        val doc256 = paragraphDocument(256)
        val runner = mountBenchmarkHarness(doc256)

        // Global warm-up so JIT/font shaping caches settle before the first timed scenario.
        runner.measure(doc256, budget = false, collapsed = true)
        runner.measure(doc256, budget = true, collapsed = true)

        val before100 = runner.measure(doc100, budget = false, collapsed = true)
        val after100 = runner.measure(doc100, budget = true, collapsed = true)
        val expanded100 = runner.measure(doc100, budget = false, collapsed = false)
        val before256 = runner.measure(doc256, budget = false, collapsed = true)
        val after256 = runner.measure(doc256, budget = true, collapsed = true)
        val expanded256 = runner.measure(doc256, budget = false, collapsed = false)

        printBenchmarkSummary(before100, after100, expanded100, before256, after256, expanded256)

        assertEquals(100, before100.composedBlocks)
        assertEquals(100, before100.measuredChildren)
        assertTrue("100-block collapsed got ${after100.composedBlocks}", after100.composedBlocks in 35..50)
        assertEquals(after100.composedBlocks, after100.measuredChildren)
        assertEquals(100, expanded100.composedBlocks)

        assertEquals(256, before256.composedBlocks)
        assertEquals(256, before256.measuredChildren)
        assertTrue("256-block collapsed got ${after256.composedBlocks}", after256.composedBlocks in 35..50)
        assertEquals(after256.composedBlocks, after256.measuredChildren)
        assertEquals(256, expanded256.composedBlocks)
    }

    /** Code-block line lower bound ignores trailing newlines, spaces, and control/BiDi characters. */
    @Test fun codeBlockMinLineCountStaysConservativeWithTrailingControlChars() {
        assertEquals(1, codeBlockMinLineCount(""))
        assertEquals(1, codeBlockMinLineCount("\n\n"))
        assertEquals(1, codeBlockMinLineCount("line1\n\u0000\u202E\n"))
        assertEquals(1, codeBlockMinLineCount("line1\n   \n"))
        assertEquals(2, codeBlockMinLineCount("line1\nline2\n"))
        assertEquals(3, codeBlockMinLineCount("a\nb\nc\nd\ne\n", maxLines = 3))
    }

    /** A budgeted sibling list at the max nesting depth still reports cutByCollapse so Read more stays armed. */
    @Test fun maxDepthBudgetedSiblingsStillReportCut() {
        var deep: MarkdownBlockFfi =
            MarkdownBlockFfi.BlockQuote(
                blocks = List(100) { paragraph("Deep $it") },
                blankLinesBefore = ByteArray(0),
            )
        repeat(MARKDOWN_MAX_BLOCK_DEPTH - 1) {
            deep = MarkdownBlockFfi.BlockQuote(blocks = listOf(deep), blankLinesBefore = ByteArray(0))
        }
        val doc = MarkdownDocumentFfi(listOf(deep), false, ByteArray(0))
        var cutObserved = false
        composeRule.setContent {
            WhiteNoiseTheme {
                val cap = collapseCapDp()
                cutObserved = rememberMarkdownCollapsedCut(doc, cap, emptySet())
                MarkdownMessageBody(document = doc, collapsedMaxBodyHeight = cap)
            }
        }
        composeRule.waitForIdle()
        assertTrue("Depth-capped budgeted siblings must still report cut for forceCollapsed", cutObserved)
    }

    private data class BenchmarkResult(
        val composedBlocks: Int,
        val measuredChildren: Int,
        val medianMs: Double,
    )

    private class BenchmarkRunner(
        private val runSample: (MarkdownDocumentFfi, Boolean, Boolean) -> BenchmarkResult,
    ) {
        /** Runs warm-up and timed samples for one benchmark scenario. */
        fun measure(
            doc: MarkdownDocumentFfi,
            budget: Boolean,
            collapsed: Boolean,
        ): BenchmarkResult = runSample(doc, budget, collapsed)
    }

    /** Mounts a single Compose host used to time fresh compositions across scenarios. */
    private fun mountBenchmarkHarness(initialDoc: MarkdownDocumentFfi): BenchmarkRunner {
        var activeDoc by mutableStateOf(initialDoc)
        var useBudget by mutableStateOf(false)
        var collapsedLayout by mutableStateOf(true)
        var generation by mutableIntStateOf(0)
        val leaves = LinkedHashSet<Any>()

        composeRule.setContent {
            BenchmarkHostContent(
                doc = activeDoc,
                useBudget = useBudget,
                collapsedLayout = collapsedLayout,
                generation = generation,
                onLeafMeasured = { leaves += it },
            )
        }
        composeRule.waitForIdle()

        return BenchmarkRunner { doc, budget, collapsed ->
            repeat(2) {
                leaves.clear()
                composeRule.runOnIdle {
                    activeDoc = doc
                    useBudget = budget
                    collapsedLayout = collapsed
                    generation++
                }
                composeRule.waitForIdle()
            }
            val samplesMs = ArrayList<Double>(BENCHMARK_SAMPLES)
            var measuredChildren = 0
            repeat(BENCHMARK_SAMPLES) {
                leaves.clear()
                val nanos =
                    measureNanoTime {
                        composeRule.runOnIdle { generation++ }
                        composeRule.waitForIdle()
                    }
                samplesMs += nanos / 1_000_000.0
                measuredChildren = leaves.size
            }
            samplesMs.sort()
            BenchmarkResult(countParagraphNodes(), measuredChildren, samplesMs[samplesMs.size / 2])
        }
    }

    /** Composable host shared across benchmark iterations so fresh compositions time cleanly. */
    @Composable
    private fun BenchmarkHostContent(
        doc: MarkdownDocumentFfi,
        useBudget: Boolean,
        collapsedLayout: Boolean,
        generation: Int,
        onLeafMeasured: (Any) -> Unit,
    ) {
        WhiteNoiseTheme {
            val cap = collapseCapDp()
            val cut = if (useBudget) rememberMarkdownCollapsedCut(doc, cap, emptySet()) else false
            key(generation) {
                Column(Modifier.width(300.dp)) {
                    if (collapsedLayout) {
                        BubbleCollapsibleFooterLayout(
                            maxBodyHeight = cap,
                            readMore = { Text("Read more") },
                            footer = { Text("12:00") },
                            forceCollapsed = cut,
                        ) {
                            MarkdownMessageBody(
                                document = doc,
                                collapsedMaxBodyHeight = cap.takeIf { useBudget },
                                onSelectableTextLayoutChanged = { leaf, layout, _ ->
                                    if (layout != null) onLeafMeasured(leaf)
                                },
                            )
                        }
                    } else {
                        MarkdownMessageBody(
                            document = doc,
                            onSelectableTextLayoutChanged = { leaf, layout, _ ->
                                if (layout != null) onLeafMeasured(leaf)
                            },
                        )
                    }
                }
            }
        }
    }

    /** Prints structured before-vs-after metrics into the test log for reporting. */
    @Suppress("LongParameterList")
    private fun printBenchmarkSummary(
        before100: BenchmarkResult,
        after100: BenchmarkResult,
        expanded100: BenchmarkResult,
        before256: BenchmarkResult,
        after256: BenchmarkResult,
        expanded256: BenchmarkResult,
    ) {
        fun fmt(
            label: String,
            r: BenchmarkResult,
        ): String {
            val ms = "%.2f".format(r.medianMs)
            return "$label: composed=${r.composedBlocks}, measured=${r.measuredChildren}, medianMs=$ms"
        }
        println("BENCHMARK_5660_START")
        println(fmt("100_BEFORE_COLLAPSED", before100))
        println(fmt("100_AFTER_COLLAPSED ", after100))
        println(fmt("100_EXPANDED        ", expanded100))
        println(fmt("256_BEFORE_COLLAPSED", before256))
        println(fmt("256_AFTER_COLLAPSED ", after256))
        println(fmt("256_EXPANDED        ", expanded256))
        println("BENCHMARK_5660_END")
    }

    /** Builds representative block samples covering paragraphs, headings, code, math, tables, lists, and rules. */
    private fun buildHeightBoundSamples(): List<Pair<String, MarkdownBlockFfi>> {
        val softBreak3 =
            MarkdownBlockFfi.Paragraph(
                listOf(
                    MarkdownInlineFfi.Text("Line 0"),
                    MarkdownInlineFfi.SoftBreak,
                    MarkdownInlineFfi.Text("Line 1"),
                    MarkdownInlineFfi.SoftBreak,
                    MarkdownInlineFfi.Text("Line 2"),
                ),
            )
        val headings =
            (1..6).map { level ->
                "h$level" to MarkdownBlockFfi.Heading(level.toUByte(), listOf(MarkdownInlineFfi.Text("Heading $level")))
            }
        val code5 =
            MarkdownBlockFfi.CodeBlock(
                kind = MarkdownCodeBlockKindFfi.FENCED,
                info = "kt",
                content = "a\nb\nc\nd\ne\n",
            )
        val table3 =
            MarkdownBlockFfi.Table(
                header = listOf(tableCell("Col A"), tableCell("Col B")),
                alignments = listOf(MarkdownAlignmentFfi.LEFT, MarkdownAlignmentFfi.LEFT),
                rows = List(3) { r -> listOf(tableCell("r$r"), tableCell("v$r")) },
            )
        val tightList =
            MarkdownBlockFfi.ListBlock(
                kind = MarkdownListKindFfi.Bullet(marker = "-"),
                tight = true,
                items = List(3) { MarkdownListItemFfi(listOf(paragraph("Item $it")), null, ByteArray(0)) },
            )
        return listOf(
            "paragraph-1" to paragraph("One line"),
            "paragraph-3-softbreak" to softBreak3,
            "code-5" to code5,
            "math" to MarkdownBlockFfi.MathBlock("x^2 + y^2 = z^2\n"),
            "table-3" to table3,
            "list-3-tight" to tightList,
            "rule" to MarkdownBlockFfi.ThematicBreak,
        ) + headings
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

    /** Builds a single plain text paragraph block. */
    private fun paragraph(text: String) = MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text(text)))

    /** Builds a single plain text table cell. */
    private fun tableCell(text: String) = MarkdownTableCellFfi(listOf(MarkdownInlineFfi.Text(text)))

    private companion object {
        const val READ_MORE_TAG = "read-more-action"
        const val BENCHMARK_SAMPLES = 7
    }
}
