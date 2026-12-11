package dev.ipf.whitenoise.android.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownCodeBlockKindFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.audio.tts.TtsVisibleTextSpan
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.markdownDocumentOf
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.ttsPassage
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsHighlightProjectionResolver
import dev.ipf.whitenoise.android.ui.conversation.messages.preparedHighlightSpeech
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Verifies Markdown TTS horizontal code-block follow and collapsed `<details>` auto-expansion. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class MarkdownTtsFollowTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Verifies horizontal follow target math keeps tokens clear of edge fades without redundant scrolls. */
    @Test
    fun codeHorizontalFollowTargetXHandlesVisibleClippedAndClampedTokens() {
        // Non-scrollable or invalid inputs never request scrolling.
        assertNull(codeHorizontalFollowTargetX(0, maxValuePx = 0, viewportWidthPx = 300, fadePx = 16f, 0f, 40f))
        assertNull(codeHorizontalFollowTargetX(0, maxValuePx = 500, viewportWidthPx = 0, fadePx = 16f, 0f, 40f))
        assertNull(codeHorizontalFollowTargetX(0, maxValuePx = 500, viewportWidthPx = 300, fadePx = 16f, 40f, 40f))

        // Token already inside [scroll + fade, scroll + viewport - fade] stays put.
        assertNull(codeHorizontalFollowTargetX(100, 700, 300, 16f, tokenLeftPx = 140f, tokenRightPx = 260f))

        // Token clipped on the right scrolls so tokenLeft sits at fadePx.
        assertEquals(234, codeHorizontalFollowTargetX(0, 700, 300, 16f, tokenLeftPx = 250f, tokenRightPx = 320f))

        // Token clipped on the left (e.g. next line starting at column 0) scrolls back to 0.
        assertEquals(0, codeHorizontalFollowTargetX(234, 700, 300, 16f, tokenLeftPx = 0f, tokenRightPx = 50f))

        // Token near the far right clamps to maxValuePx.
        assertEquals(700, codeHorizontalFollowTargetX(200, 700, 300, 16f, tokenLeftPx = 850f, tokenRightPx = 980f))
    }

    /** Verifies a collapsed `<details>` disclosure auto-expands when active TTS speech enters its body. */
    @Test
    fun collapsedDetailsAutoExpandsWhenActiveTtsEntersBody() {
        val document =
            markdownDocumentOf(
                MarkdownBlockFfi.Details(
                    open = false,
                    summary = listOf(MarkdownInlineFfi.Text("Details summary")),
                    body = listOf(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("Secret detail line.")))),
                    blankLinesBefore = byteArrayOf(0),
                ),
            )
        val projection = markdownDocumentToSpeakableProjection(document)
        val prepared = preparedHighlightSpeech(projection)
        val resolver = TtsHighlightProjectionResolver(projection, prepared)
        var activeSentence by mutableIntStateOf(0)
        val reportedLeaves = mutableSetOf<String>()

        composeRule.setContent {
            WhiteNoiseTheme {
                val passage = ttsPassage(projection, activeSentence)
                MarkdownMessageBody(
                    document = document,
                    ttsLeafHighlightResolver = resolver.resolverFor(passage, "m1"),
                    ttsSentenceLayoutReporter = { leafId, _, layout, coordinates ->
                        if (layout != null && coordinates != null) reportedLeaves += leafId
                    },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Details summary").assertIsDisplayed()
        composeRule.onNodeWithText("Secret detail line.").assertDoesNotExist()

        composeRule.runOnIdle { activeSentence = 1 }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Secret detail line.").assertIsDisplayed()
        assertTrue("auto-expanded details leaf must report layout", "b0/d/b0" in reportedLeaves)
    }

    /** Verifies wide code blocks pan horizontally when the active TTS word moves off the right edge. */
    @Test
    fun wideCodeBlockAutoScrollsHorizontallyToKeepActiveWordVisible() {
        val code =
            "val firstIdentifier = 1; val secondIdentifier = 2; val thirdIdentifier = 3; val finalTargetToken = 42"
        val document =
            markdownDocumentOf(
                MarkdownBlockFfi.CodeBlock(
                    kind = MarkdownCodeBlockKindFfi.FENCED,
                    info = "kotlin",
                    content = code,
                ),
            )
        val projection = markdownDocumentToSpeakableProjection(document)
        val prepared = preparedHighlightSpeech(projection)
        val resolver = TtsHighlightProjectionResolver(projection, prepared)
        val tokenStart = code.indexOf("finalTargetToken")
        val tokenEnd = tokenStart + "finalTargetToken".length
        var activeWordStart by mutableIntStateOf(0)
        var activeWordEnd by mutableIntStateOf(3)

        composeRule.setContent {
            WhiteNoiseTheme {
                val passage = ttsPassage(projection, 0, TtsVisibleTextSpan("b0/code", activeWordStart, activeWordEnd))
                Box(Modifier.width(180.dp)) {
                    MarkdownMessageBody(
                        document = document,
                        ttsLeafHighlightResolver = resolver.resolverFor(passage, "m1"),
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val initialRange =
            composeRule.onNodeWithText(code).fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue(
            "wide code block must overflow horizontally: ${initialRange.maxValue()}",
            initialRange.maxValue() > 50f,
        )
        assertEquals(0f, initialRange.value(), 1f)

        composeRule.runOnIdle {
            activeWordStart = tokenStart
            activeWordEnd = tokenEnd
        }
        composeRule.waitForIdle()
        val scrolledRange =
            composeRule.onNodeWithText(code).fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue(
            "wide code block must pan to reveal finalTargetToken: ${scrolledRange.value()}/${scrolledRange.maxValue()}",
            scrolledRange.value() > 50f,
        )
    }
}
