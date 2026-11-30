package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageSearchHighlight
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A Markdown leaf composes once per entry unless a highlight needs its measured layout. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MarkdownLeafCompositionTest {
    @get:Rule
    val composeRule = createComposeRule()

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

    @Test
    fun idleLeafComposesOnceAndStillReportsItsLayout() {
        val selectable = mutableMapOf<Any, TextLayoutResult?>()
        val links = mutableMapOf<Any, TextLayoutResult?>()
        val shown = mutableStateOf(true)
        val runs =
            countComposableRuns(LEAF) {
                composeRule.setContent {
                    WhiteNoiseTheme {
                        if (shown.value) {
                            MarkdownMessageBody(
                                document,
                                onSelectableTextLayoutChanged = { key, layout, _ -> selectable[key] = layout },
                                onLinkTextLayoutChanged = { key, _, layout, _ -> links[key] = layout },
                            )
                        }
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

    @Test
    fun searchMatchStillRecomposesWithTheMeasuredLayout() {
        val runs =
            countComposableRuns(LEAF) {
                composeRule.setContent {
                    WhiteNoiseTheme {
                        MarkdownMessageBody(document, searchHighlight = MessageSearchHighlight("needle", Color.Yellow))
                    }
                }
                composeRule.waitForIdle()
            }
        assertTrue("a marked leaf reads its layout to paint the match", runs >= 2)
    }

    private companion object {
        const val LEAF = "MarkdownBodyText"
    }
}
