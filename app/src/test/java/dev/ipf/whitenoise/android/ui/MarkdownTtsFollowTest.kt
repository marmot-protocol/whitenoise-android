package dev.ipf.whitenoise.android.ui

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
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

        // The resting inset is clear when the corresponding fade is gone, even for a wide token.
        assertNull(codeHorizontalFollowTargetX(0, 700, 300, 16f, tokenLeftPx = 12f, tokenRightPx = 62f))
        assertNull(codeHorizontalFollowTargetX(700, 700, 300, 16f, tokenLeftPx = 724f, tokenRightPx = 988f))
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

    /** Verifies wide code blocks expose both edge words and use the scrolled inset when following a middle word. */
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
        val middleStart = code.indexOf("secondIdentifier")
        val middleEnd = middleStart + "secondIdentifier".length
        var measured: TextLayoutResult? = null
        var activeWordStart by mutableIntStateOf(0)
        var activeWordEnd by mutableIntStateOf(3)

        composeRule.setContent {
            WhiteNoiseTheme {
                val passage = ttsPassage(projection, 0, TtsVisibleTextSpan("b0/code", activeWordStart, activeWordEnd))
                Box(Modifier.width(180.dp)) {
                    MarkdownMessageBody(
                        document = document,
                        ttsLeafHighlightResolver = resolver.resolverFor(passage, "m1"),
                        ttsSentenceLayoutReporter = { _, _, result, _ -> if (result != null) measured = result },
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
            activeWordStart = middleStart
            activeWordEnd = middleEnd
        }
        composeRule.waitForIdle()
        val left = requireNotNull(measured).getBoundingBox(middleStart).left
        assertEquals("the leading inset moves the spoken word", left + 12f - 16f, initialRange.value(), 1f)

        composeRule.runOnIdle {
            activeWordStart = code.lastIndexOf("42")
            activeWordEnd = code.length
        }
        composeRule.waitForIdle()
        assertEquals(initialRange.maxValue(), initialRange.value(), 1f)

        composeRule.runOnIdle {
            activeWordStart = 0
            activeWordEnd = 3
        }
        composeRule.waitForIdle()
        assertEquals(0f, initialRange.value(), 1f)
    }

    /** Verifies a target arriving during an active programmatic pan is still revealed on settle even if paused. */
    @Test
    fun overlappingHorizontalScrollRevealsLatestTargetAfterSettleEvenWhenPaused() {
        val code =
            "val firstIdentifier = 1; val secondIdentifier = 2; val thirdIdentifier = 3; val finalTargetToken = 42"
        val tokenStart = code.indexOf("finalTargetToken")
        val tokenEnd = tokenStart + "finalTargetToken".length
        var highlight by mutableStateOf<TtsLeafHighlight?>(
            TtsLeafHighlight(sentenceRanges = listOf(0 until code.length), word = 0 until 3),
        )
        val host = mountHorizontalFollowHost(code) { highlight }

        val scrollStarted = CompletableDeferred<Unit>()
        val releaseScroll = CompletableDeferred<Unit>()
        host.scope.launch {
            host.scrollState.scroll(MutatePriority.Default) {
                scrollBy(40f)
                scrollStarted.complete(Unit)
                releaseScroll.await()
            }
        }
        composeRule.waitUntil(5_000) { scrollStarted.isCompleted }

        // A new target arrives while scrolling and playback immediately pauses (no subsequent updates).
        composeRule.runOnIdle {
            highlight = TtsLeafHighlight(sentenceRanges = listOf(0 until code.length), word = tokenStart until tokenEnd)
        }
        composeRule.waitForIdle()
        assertEquals(40, host.scrollState.value)

        // Once the overlapping scroll completes, horizontal follow must still reveal finalTargetToken.
        composeRule.runOnIdle { releaseScroll.complete(Unit) }
        composeRule.waitUntil(5_000) { host.scrollState.value > 100 }
        composeRule.waitForIdle()
        val (leftPx, rightPx) =
            requireNotNull(codeHighlightHorizontalSpan(requireNotNull(host.layout), tokenStart until tokenEnd))
        assertNull(
            "finalTargetToken must sit inside the clear horizontal viewport after settle",
            codeHorizontalFollowTargetX(
                host.scrollState.value,
                host.scrollState.maxValue,
                host.viewportPx,
                host.fadePx,
                leftPx,
                rightPx,
            ),
        )
    }

    /** Verifies an active manual horizontal drag is not overridden by a target arriving mid-drag. */
    @Test
    fun manualHorizontalDragIsNotOverriddenByMidDragTarget() {
        val code =
            "val firstIdentifier = 1; val secondIdentifier = 2; val thirdIdentifier = 3; val finalTargetToken = 42"
        val midStart = code.indexOf("secondIdentifier")
        val midEnd = midStart + "secondIdentifier".length
        var highlight by mutableStateOf<TtsLeafHighlight?>(
            TtsLeafHighlight(sentenceRanges = listOf(0 until code.length), word = midStart until midEnd),
        )
        val host = mountHorizontalFollowHost(code) { highlight }
        composeRule.waitUntil(5_000) { host.scrollState.value > 0 }
        composeRule.waitForIdle()
        val initialAutoOffset = host.scrollState.value

        composeRule.onNodeWithText(code).performTouchInput {
            down(centerRight)
            moveBy(Offset(-140f, 0f))
        }
        composeRule.waitForIdle()
        val draggedOffset = host.scrollState.value
        assertTrue(
            "manual drag must advance past initial follow ($initialAutoOffset), got $draggedOffset",
            draggedOffset > initialAutoOffset + 30,
        )

        // Target update to offset 0 arrives while the user is actively dragging; releasing must not snap back.
        composeRule.runOnIdle {
            highlight = TtsLeafHighlight(sentenceRanges = listOf(0 until code.length), word = 0 until 3)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(code).performTouchInput { up() }
        composeRule.waitForIdle()
        assertTrue(
            "manual drag position must be preserved after release, got ${host.scrollState.value} vs $draggedOffset",
            host.scrollState.value >= draggedOffset - 5,
        )
    }

    private class HorizontalFollowHost(
        val scrollState: ScrollState,
        val scope: CoroutineScope,
        private val layoutState: () -> TextLayoutResult?,
        private val viewportState: () -> Int,
        private val fadeState: () -> Float,
    ) {
        val layout: TextLayoutResult? get() = layoutState()
        val viewportPx: Int get() = viewportState()
        val fadePx: Float get() = fadeState()
    }

    private fun mountHorizontalFollowHost(
        code: String,
        highlightProvider: () -> TtsLeafHighlight?,
    ): HorizontalFollowHost {
        lateinit var scrollState: ScrollState
        lateinit var scope: CoroutineScope
        var measuredLayout by mutableStateOf<TextLayoutResult?>(null)
        var measuredViewportPx by mutableIntStateOf(0)
        var measuredFadePx by mutableFloatStateOf(0f)

        composeRule.setContent {
            WhiteNoiseTheme {
                scrollState = rememberScrollState()
                scope = rememberCoroutineScope()
                HorizontalFollowFixture(
                    code = code,
                    scrollState = scrollState,
                    layout = measuredLayout,
                    highlight = highlightProvider(),
                    onMeasured = { result, viewport, fade ->
                        measuredViewportPx = viewport
                        measuredFadePx = fade
                        if (result != null && measuredLayout?.size != result.size) measuredLayout = result
                    },
                )
            }
        }
        composeRule.waitUntil(5_000) { scrollState.maxValue > 100 && measuredLayout != null }
        return HorizontalFollowHost(
            scrollState = scrollState,
            scope = scope,
            layoutState = { measuredLayout },
            viewportState = { measuredViewportPx },
            fadeState = { measuredFadePx },
        )
    }

    @Suppress("FunctionNaming")
    @Composable
    private fun HorizontalFollowFixture(
        code: String,
        scrollState: ScrollState,
        layout: TextLayoutResult?,
        highlight: TtsLeafHighlight?,
        onMeasured: (TextLayoutResult?, Int, Float) -> Unit,
    ) {
        val density = LocalDensity.current
        val viewportPx = remember(density) { with(density) { 180.dp.roundToPx() } }
        val fadePx = remember(density) { with(density) { MARKDOWN_CODE_OVERFLOW_FADE_WIDTH.toPx() } }
        LaunchedEffect(viewportPx, fadePx) { onMeasured(null, viewportPx, fadePx) }
        MarkdownCodeHorizontalFollowEffect(scrollState, layout, highlight, viewportPx, fadePx)
        Text(
            text = code,
            maxLines = 1,
            softWrap = false,
            onTextLayout = { onMeasured(it, viewportPx, fadePx) },
            modifier = Modifier.width(180.dp).horizontalScroll(scrollState),
        )
    }
}
