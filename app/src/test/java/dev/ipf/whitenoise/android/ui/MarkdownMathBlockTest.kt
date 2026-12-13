package dev.ipf.whitenoise.android.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventReaderBlock
import dev.ipf.whitenoise.android.ui.conversation.nostr.nostrReaderBlockItems
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies offline display-math parsing, bounds, fallback, reader parity, and recycling (#5164). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MarkdownMathBlockTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun parserHandlesFractionsSuperscriptsRootsAndMultilineEquations() {
        val quadratic = requireNotNull(parseDisplayMath("""x = \frac{-b \pm \sqrt{b^2 - 4ac}}{2a}"""))
        assertTrue(quadratic.hasTypesetStructure)
        assertEquals(1, quadratic.lines.size)
        assertTrue(quadratic.accessibleText.contains("±"))
        assertTrue(quadratic.accessibleText.contains("√"))

        val sum = requireNotNull(parseDisplayMath("""\sum_{i=1}^{n} i^2 = \frac{n(n+1)(2n+1)}{6}"""))
        assertTrue(sum.hasTypesetStructure)
        assertTrue(sum.accessibleText.contains("∑"))

        val aligned =
            requireNotNull(
                parseDisplayMath(
                    """
                    \begin{aligned}
                    a^2 + b^2 &= c^2 \\
                    E &= mc^2
                    \end{aligned}
                    """.trimIndent(),
                ),
            )
        assertTrue(aligned.hasTypesetStructure)
        assertEquals(2, aligned.lines.size)
        assertEquals(2, aligned.lines[0].cells.size)

        val cases =
            requireNotNull(
                parseDisplayMath(
                    """
                    \begin{cases}
                    x^2 & x \ge 0 \\
                    -x & x < 0
                    \end{cases}
                    """.trimIndent(),
                ),
            )
        assertTrue(cases.casesBrace)
        assertEquals(2, cases.lines.size)
    }

    @Test
    fun malformedUnsupportedAndOversizedExpressionsFallBackToNull() {
        assertNull(parseDisplayMath(""))
        assertNull(parseDisplayMath("   "))
        assertNull(parseDisplayMath("""\frac{1}"""))
        assertNull(parseDisplayMath("""\frac{1}{2"""))
        assertNull(parseDisplayMath("""\left( x + 1"""))
        assertNull(parseDisplayMath("""\input{/etc/passwd}"""))
        assertNull(parseDisplayMath("""\write18{rm -rf /}"""))
        assertNull(parseDisplayMath("""\begin{tikzpicture}\draw (0,0)--(1,1);\end{tikzpicture}"""))
        assertNull(parseDisplayMath("x^2 + ".repeat(500)))
        assertNull(parseDisplayMath("{".repeat(12) + "x" + "}".repeat(12)))
        assertNull(parseDisplayMath("\\sqrt ".repeat(9) + "x"))
        assertNull(parseDisplayMath("\\sqrt{".repeat(9) + "x" + "}".repeat(9)))
        assertNotNull(parseDisplayMath("\\sqrt ".repeat(8) + "x"))
        assertNull(parseDisplayMath("x^2 % explanation"))
        assertNull(parseDisplayMath("""\text{50% off} + x^2"""))
        assertNull(parseDisplayMath("a " + "& ".repeat(80) + "b"))
        assertNull(parseDisplayMath((1..20).joinToString(" \\\\ ") { "x_$it = $it" }))

        val plainAscii = requireNotNull(parseDisplayMath("a + b"))
        assertFalse(plainAscii.hasTypesetStructure)
    }

    @Test
    fun alignedEquationRowsShareHorizontalAlignmentPointAcrossUnequalCellWidths() {
        val alignedTex =
            """
            \begin{aligned}
            a^2 + b^2 &= c^2 \\
            E &= mc^2
            \end{aligned}
            """.trimIndent()
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface {
                    MarkdownMessageBody(
                        document =
                            MarkdownDocumentFfi(
                                blocks = listOf(MarkdownBlockFfi.MathBlock(alignedTex)),
                                truncated = false,
                                blankLinesBefore = byteArrayOf(0),
                            ),
                    )
                }
            }
        }
        val equalsNodes = composeRule.onAllNodesWithText("=", useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals(2, equalsNodes.size)
        assertEquals(
            equalsNodes[0].boundsInRoot.left,
            equalsNodes[1].boundsInRoot.left,
            0.5f,
        )
    }

    @Test
    fun sparseAlignedEquationComposesOnlyParsedCellsNotDenseEmptyPadding() {
        val wideRow = (1..10).joinToString(" & ") { "c_$it" }
        val shortRows = (1..10).joinToString(" \\\\ ") { "r_$it" }
        val sparseTex = "$wideRow \\\\ $shortRows"
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface {
                    MarkdownMessageBody(
                        document =
                            MarkdownDocumentFfi(
                                blocks = listOf(MarkdownBlockFfi.MathBlock(sparseTex)),
                                truncated = false,
                                blankLinesBefore = byteArrayOf(0),
                            ),
                    )
                }
            }
        }
        // 10 cells in the wide row + 1 cell in each of 10 short rows = 20 cells (not 11 * 10 = 110).
        val renderedCells =
            composeRule.onAllNodesWithTag(MARKDOWN_MATH_CELL_TAG, useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals(20, renderedCells.size)
    }

    @Test
    fun readerChunkingKeepsOversizedMathWithSupportedTailInSourceFallback() {
        val tailEquation = """E = \frac{mc^2}{\sqrt{1 - v^2/c^2}}"""
        val oversizedMath = "x_1 + ".repeat(700) + "\n" + tailEquation
        val doc =
            MarkdownDocumentFfi(
                blocks = listOf(MarkdownBlockFfi.MathBlock(oversizedMath)),
                truncated = false,
                blankLinesBefore = byteArrayOf(0),
            )
        val items = nostrReaderBlockItems(doc)
        assertTrue(items.size > 1)
        assertTrue(items.all { !it.allowDisplayMathTypesetting })

        composeRule.setContent {
            WhiteNoiseTheme {
                Surface {
                    Column {
                        items.forEach { item ->
                            NostrEventReaderBlock(
                                block = item.block,
                                mentionDisplayName = { null },
                                onNostrProfileTap = {},
                                allowDisplayMathTypesetting = item.allowDisplayMathTypesetting,
                            )
                        }
                    }
                }
            }
        }
        assertEquals(0, composeRule.onAllNodesWithTag(MARKDOWN_MATH_TYPESET_TAG).fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithTag(MARKDOWN_MATH_COPY_TAG).fetchSemanticsNodes().size)
        composeRule.onNodeWithText(tailEquation, substring = true).assertIsDisplayed()
    }

    @Test
    fun supportedEquationRendersTypesetWithAccessibleTextAndCopiesOriginalTex() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tex = """E = \frac{mc^2}{\sqrt{1 - v^2/c^2}}"""
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface {
                    MarkdownMessageBody(
                        document =
                            MarkdownDocumentFfi(
                                blocks = listOf(MarkdownBlockFfi.MathBlock(tex)),
                                truncated = false,
                                blankLinesBefore = byteArrayOf(0),
                            ),
                    )
                }
            }
        }

        composeRule.onNodeWithTag(MARKDOWN_MATH_TYPESET_TAG).assertIsDisplayed()
        val expectedPrefix = context.getString(R.string.markdown_math_accessibility_format, "").trim()
        composeRule
            .onNode(
                SemanticsMatcher("has math accessibility description") { node ->
                    node.config
                        .getOrElse(SemanticsProperties.ContentDescription) { emptyList() }
                        .any { it.startsWith(expectedPrefix) && it.contains("√") }
                },
            ).assertIsDisplayed()

        composeRule.onNodeWithTag(MARKDOWN_MATH_COPY_TAG).performClick()
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val copied =
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString()
        assertEquals(tex, copied)
    }

    @Test
    fun malformedExpressionFallsBackToRawSourceInChatAndMessageReader() {
        val badTex = """\input{/etc/passwd} + \frac{1}"""
        val block = MarkdownBlockFfi.MathBlock(badTex)
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface {
                    NostrEventReaderBlock(
                        block = block,
                        mentionDisplayName = { null },
                        onNostrProfileTap = {},
                    )
                }
            }
        }
        assertEquals(0, composeRule.onAllNodesWithTag(MARKDOWN_MATH_TYPESET_TAG).fetchSemanticsNodes().size)
        composeRule.onNodeWithText(badTex).assertIsDisplayed()
    }

    @Test
    fun recycledMathSlotNeverRetainsPreviousMessagesFormula() {
        var activeTex by mutableStateOf("""\alpha^2 + \beta^2 = \gamma^2""")
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface {
                    MarkdownMessageBody(
                        document =
                            MarkdownDocumentFfi(
                                blocks = listOf(MarkdownBlockFfi.MathBlock(activeTex)),
                                truncated = false,
                                blankLinesBefore = byteArrayOf(0),
                            ),
                    )
                }
            }
        }
        composeRule.onNodeWithText("α", useUnmergedTree = true).assertIsDisplayed()

        activeTex = """\sum_{k=1}^{n} \omega_k"""
        composeRule.waitForIdle()
        composeRule.onNodeWithText("∑", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("ω", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(
            0,
            composeRule
                .onAllNodes(
                    SemanticsMatcher("stale alpha glyph") { node ->
                        node.config
                            .getOrElse(SemanticsProperties.Text) { emptyList() }
                            .any { it.text == "α" }
                    },
                    useUnmergedTree = true,
                ).fetchSemanticsNodes()
                .size,
        )
    }
}
