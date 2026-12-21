package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi
import dev.ipf.whitenoise.android.ui.LocalMessageSearchHighlight
import dev.ipf.whitenoise.android.ui.MarkdownMessageBody
import dev.ipf.whitenoise.android.ui.MarkdownTextLayoutTracker
import dev.ipf.whitenoise.android.ui.TtsLeafHighlight
import dev.ipf.whitenoise.android.ui.TtsSentenceLayoutReporter
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.markdownDocumentOf
import dev.ipf.whitenoise.android.ui.markdownLeafLinks
import dev.ipf.whitenoise.android.ui.rememberMarkdownBodyTextHighlightModifier
import dev.ipf.whitenoise.android.ui.textLayoutGeometryChanged
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies idle plain-text and Markdown leaves avoid snapshot layout churn while still activating
 * stationary search highlights, TTS layout reporting, and row accessibility actions immediately.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class IdleTextLeafLayoutTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Idle plain-text binding skips recomposition on layout and activates stationary search and TTS. */
    @Test
    fun idlePlainTextBindingAvoidsRecompositionAndActivatesStationaryHighlights() {
        val bodyText = "Stationary target message for highlight check"
        var compositions = 0
        var layoutCalls = 0
        var latestBinding: BubblePlainTextLayoutBinding? = null
        var searchHighlight by mutableStateOf<MessageSearchHighlight?>(null)
        var plainHighlight by mutableStateOf<TtsLeafHighlight?>(null)
        var sentenceReporter by mutableStateOf<TtsSentenceLayoutReporter?>(null)

        composeRule.setContent {
            WhiteNoiseTheme {
                compositions++
                val binding =
                    rememberBubblePlainTextLayoutBinding(
                        bodyText = bodyText,
                        plainHighlight = plainHighlight,
                        highlightStyle = testHighlightStyle(),
                        searchHighlight = searchHighlight,
                        sentenceLayoutReporter = sentenceReporter,
                        onTextLayoutCallback = { layoutCalls++ },
                    )
                latestBinding = binding
                Text(
                    text = bodyText,
                    modifier = binding.highlightModifier.then(binding.positionedModifier),
                    onTextLayout = binding.onTextLayout,
                )
            }
        }
        composeRule.waitForIdle()

        assertEquals("idle onTextLayout must not trigger a recomposition", 1, compositions)
        assertEquals(1, layoutCalls)
        assertSame(Modifier, checkNotNull(latestBinding).highlightModifier)
        assertSame(Modifier, checkNotNull(latestBinding).positionedModifier)

        composeRule.runOnIdle {
            searchHighlight = MessageSearchHighlight(needle = "target", fill = Color.Yellow)
        }
        composeRule.waitForIdle()

        assertTrue(
            "stationary search activation must attach highlight modifier immediately",
            checkNotNull(latestBinding).highlightModifier !== Modifier,
        )

        var reportedLayout: TextLayoutResult? = null
        var reportedCoordinates: LayoutCoordinates? = null
        composeRule.runOnIdle {
            plainHighlight = TtsLeafHighlight(sentenceRanges = listOf(0 until 10), word = 0 until 10)
            sentenceReporter = { _, _, layout, coordinates ->
                if (layout != null && coordinates != null) {
                    reportedLayout = layout
                    reportedCoordinates = coordinates
                }
            }
        }
        composeRule.waitForIdle()

        assertNotNull("stationary TTS reporter must receive the measured layout", reportedLayout)
        assertNotNull("stationary TTS reporter must receive attached coordinates", reportedCoordinates)
    }

    /** First-frame active highlights trigger one layout-driven recomposition and then settle. */
    @Test
    fun firstFrameActivePlainTextHighlightReceivesMeasuredLayoutOnceAndSettles() {
        val bodyText = "First-frame target message"
        var compositions = 0
        var layoutCalls = 0
        var latestBinding: BubblePlainTextLayoutBinding? = null
        val activeSearch = MessageSearchHighlight(needle = "target", fill = Color.Yellow)

        composeRule.setContent {
            WhiteNoiseTheme {
                compositions++
                val binding =
                    rememberBubblePlainTextLayoutBinding(
                        bodyText = bodyText,
                        plainHighlight = null,
                        highlightStyle = testHighlightStyle(),
                        searchHighlight = activeSearch,
                        sentenceLayoutReporter = null,
                        onTextLayoutCallback = { layoutCalls++ },
                    )
                latestBinding = binding
                Text(
                    text = bodyText,
                    modifier = binding.highlightModifier.then(binding.positionedModifier),
                    onTextLayout = binding.onTextLayout,
                )
            }
        }
        composeRule.waitForIdle()

        assertEquals("initial layout must trigger one highlight recomposition and settle", 2, compositions)
        assertEquals(1, layoutCalls)
        assertTrue(checkNotNull(latestBinding).highlightModifier !== Modifier)
    }

    /** Attaching only the TTS sentence reporter to a settled plain-text leaf delivers cached layout and coordinates. */
    @Test
    fun stationaryPlainTextReporterOnlyUpdateDeliversLayoutAndCoordinates() {
        val bodyText = "Reporter-only stationary plain text"
        var layoutCalls = 0
        var sentenceReporter by mutableStateOf<TtsSentenceLayoutReporter?>(null)
        var reportedLayout: TextLayoutResult? = null
        var reportedCoordinates: LayoutCoordinates? = null

        composeRule.setContent {
            WhiteNoiseTheme {
                val binding =
                    rememberBubblePlainTextLayoutBinding(
                        bodyText = bodyText,
                        plainHighlight = null,
                        highlightStyle = testHighlightStyle(),
                        searchHighlight = null,
                        sentenceLayoutReporter = sentenceReporter,
                        onTextLayoutCallback = { layoutCalls++ },
                    )
                Text(
                    text = bodyText,
                    modifier = binding.highlightModifier.then(binding.positionedModifier),
                    onTextLayout = binding.onTextLayout,
                )
            }
        }
        composeRule.waitForIdle()
        assertEquals(1, layoutCalls)

        composeRule.runOnIdle {
            sentenceReporter = { _, _, layout, coordinates ->
                if (layout != null && coordinates != null) {
                    reportedLayout = layout
                    reportedCoordinates = coordinates
                }
            }
        }
        composeRule.waitForIdle()

        assertNotNull("reporter-only update must receive cached layout", reportedLayout)
        assertNotNull("reporter-only update must receive attached coordinates", reportedCoordinates)
        assertTrue("reporter-only activation must deliver layout cleanly", layoutCalls >= 1)
    }

    /** A stationary Markdown leaf reports measured layout and coordinates when TTS attaches later. */
    @Test
    fun stationaryMarkdownLeafActivatesTtsReporterAndSearchHighlightWithoutScroll() {
        val text = "Stationary markdown paragraph with target word."
        val document = markdownDocumentOf(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text(text))))
        var searchHighlight by mutableStateOf<MessageSearchHighlight?>(null)
        var reporter by mutableStateOf<TtsSentenceLayoutReporter?>(null)
        var reportedLeafId: String? = null
        var reportedLayout: TextLayoutResult? = null
        var reportedCoordinates: LayoutCoordinates? = null

        composeRule.setContent {
            WhiteNoiseTheme {
                MarkdownMessageBody(
                    document = document,
                    ttsSentenceLayoutReporter = reporter,
                    searchHighlight = searchHighlight,
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(text).assertIsDisplayed()

        composeRule.runOnIdle {
            reporter = { leafId, _, layout, coordinates ->
                if (layout != null && coordinates != null) {
                    reportedLeafId = leafId
                    reportedLayout = layout
                    reportedCoordinates = coordinates
                }
            }
        }
        composeRule.waitForIdle()

        assertEquals("b0", reportedLeafId)
        assertNotNull(reportedLayout)
        assertNotNull(reportedCoordinates)

        composeRule.runOnIdle {
            searchHighlight = MessageSearchHighlight(needle = "target", fill = Color.Yellow)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(text).assertIsDisplayed()
    }

    /** A Markdown leaf with an active search highlight at first frame subscribes to one layout recomposition. */
    @Test
    fun firstFrameActiveMarkdownHighlightSubscribesOnceAndSettles() {
        val text = "First-frame markdown target word."
        var compositions = 0
        var layoutCalls = 0
        val observedLayouts = mutableListOf<TextLayoutResult?>()
        var latestModifier: Modifier = Modifier
        val activeSearch = MessageSearchHighlight(needle = "target", fill = Color.Yellow)

        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalMessageSearchHighlight provides activeSearch) {
                    compositions++
                    val tracker = remember { MarkdownTextLayoutTracker() }
                    var highlightLayoutVersion by remember { mutableIntStateOf(0) }
                    val highlightModifier =
                        rememberMarkdownBodyTextHighlightModifier("b0", text, tracker) { highlightLayoutVersion }
                    observedLayouts += tracker.layoutResult
                    latestModifier = highlightModifier
                    Text(
                        text = text,
                        modifier = highlightModifier,
                        onTextLayout = { layout ->
                            layoutCalls++
                            val changed = textLayoutGeometryChanged(tracker.layoutResult, layout)
                            tracker.layoutResult = layout
                            if (changed && tracker.needsHighlight) highlightLayoutVersion++
                        },
                    )
                }
            }
        }
        composeRule.waitForIdle()

        assertEquals("first-frame active Markdown highlight must recompose once and settle", 2, compositions)
        assertTrue(layoutCalls >= 1)
        assertEquals(listOf(false, true), observedLayouts.map { it != null })
        assertTrue(latestModifier !== Modifier)
    }

    /** Single-pass link extraction skips link-free text and deduplicates repeated destinations. */
    @Test
    fun markdownLeafLinksSkipsEmptyAnnotationsAndDeduplicatesDestinations() {
        val plain = markdownLeafLinks(AnnotatedString("plain paragraph"))
        assertFalse(plain.hasAnnotations)
        assertTrue(plain.destinations.isEmpty())

        val linked =
            buildAnnotatedString {
                pushLink(LinkAnnotation.Url("https://example.org/a"))
                append("first")
                pop()
                append(" ")
                pushLink(LinkAnnotation.Url("https://example.org/a"))
                append("duplicate")
                pop()
                append(" ")
                pushLink(LinkAnnotation.Url("https://example.org/b"))
                append("second")
                pop()
            }
        val extracted = markdownLeafLinks(linked)
        assertTrue(extracted.hasAnnotations)
        assertEquals(listOf("https://example.org/a", "https://example.org/b"), extracted.destinations)
    }

    /** Clearing forwarded text actions removes the leaf owner from the row action registry. */
    @Test
    fun forwardTextActionsRemovesOwnerWhenActionsClear() {
        val registry = MessageRowTextActions()
        var actions by mutableStateOf<List<CustomAccessibilityAction>>(emptyList())

        composeRule.setContent {
            CompositionLocalProvider(LocalMessageRowTextActions provides registry) {
                ForwardTextActionsToMessageRow(actions)
            }
        }
        composeRule.waitForIdle()
        assertTrue(registry.actions.isEmpty())

        composeRule.runOnIdle {
            actions = listOf(CustomAccessibilityAction("Copy link") { true })
        }
        composeRule.waitForIdle()
        assertEquals(listOf("Copy link"), registry.actions.map(CustomAccessibilityAction::label))

        composeRule.runOnIdle { actions = emptyList() }
        composeRule.waitForIdle()
        assertTrue("clearing actions must dispose the owner entry", registry.actions.isEmpty())
    }

    /** Editing a Markdown leaf to remove its last link disposes the prior link layout entry. */
    @Test
    fun editingMarkdownLeafToRemoveLinksDisposesPriorLinkEntry() {
        val linkedDoc =
            markdownDocumentOf(
                MarkdownBlockFfi.Paragraph(
                    listOf(
                        MarkdownInlineFfi.Link(
                            dest = "https://example.org",
                            title = null,
                            children = listOf(MarkdownInlineFfi.Text("example")),
                            classification = MarkdownLinkDestinationKindFfi.WEB,
                            verdict = MarkdownLinkVerdictFfi.External("https://example.org", null, emptyList()),
                        ),
                    ),
                ),
            )
        val plainDoc = markdownDocumentOf(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text("plain text"))))
        var document by mutableStateOf(linkedDoc)
        val activeLinkLeaves = mutableSetOf<Any>()

        composeRule.setContent {
            WhiteNoiseTheme {
                MarkdownMessageBody(
                    document = document,
                    onLinkTextLayoutChanged = { key, _, layout, coordinates ->
                        if (layout != null && coordinates != null) {
                            activeLinkLeaves += key
                        } else {
                            activeLinkLeaves -= key
                        }
                    },
                )
            }
        }
        composeRule.waitForIdle()
        assertTrue("linked Markdown leaf must register a link layout entry", activeLinkLeaves.isNotEmpty())

        composeRule.runOnIdle { document = plainDoc }
        composeRule.waitForIdle()
        assertTrue("removing links on edit must dispose the prior link layout entry", activeLinkLeaves.isEmpty())
    }

    private fun testHighlightStyle() =
        TtsReadAloudHighlightStyle(
            sentenceFill = Color.LightGray,
            sentenceMarker = Color.DarkGray,
            wordMarker = Color.Blue,
        )
}
