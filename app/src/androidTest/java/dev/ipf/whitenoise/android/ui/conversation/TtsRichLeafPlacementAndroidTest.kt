package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownCodeBlockKindFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.MarkdownMessageBody
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.RICH_BODY
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.ReplayEngine
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.appState
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.descendants
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.group
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.mountTtsTimelineRow
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.projectSpeakableEntry
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.richDocument
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.speakableRecord
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.text
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsReadAloudHighlightRangeKey
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsReadAloudSentenceHighlightRangeKey
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/**
 * Placement where spoken and visible text diverge.
 *
 * `TtsHighlightPlacementAndroidTest` uses one plain paragraph, where the spoken
 * offset and the rendered offset happen to agree. The mapping that actually
 * carries risk is the one that survives content the projection speaks
 * differently from how the bubble draws it: several Markdown leaves in one
 * message, and a bare URL that speech omits entirely while the bubble still
 * shows it. In that case an engine range near the start of the spoken text
 * addresses a word far along the rendered line, and an off-by-the-URL mapping
 * is invisible to any presence-only assertion.
 *
 * Offsets are taken from the projection the app itself built, which is exactly
 * the coordinate space engine callbacks arrive in.
 */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class TtsRichLeafPlacementAndroidTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val engine = ReplayEngine()
    private lateinit var appState: WhiteNoiseAppState
    private lateinit var controller: ConversationController

    @Before
    fun setUp() {
        appState = appState(context)
        controller =
            ConversationController(
                appState = appState,
                initialGroup = group(name = "Rich leaf placement group"),
            )
        appState.ttsController.attachEngine(engine)
    }

    @Test
    fun aWordAfterAnOmittedUrlIsHighlightedInItsRenderedPlace() {
        val entry = startSpeaking(OMITTED_URL_BODY, omittedUrlDocument())

        // The URL is not spoken, so "details" sits far earlier in the spoken
        // text than in the rendered line. That offset difference is the point.
        val payload = engine.submitted.first()
        val offset = payload.indexOf(WORD_AFTER_URL)
        check(offset >= 0) { "fixture word missing from engine payload: '$payload'" }
        engine.range(0, offset, offset + WORD_AFTER_URL.length)
        composeRule.waitForIdle()

        assertEquals(
            "the marker did not land on \"$WORD_AFTER_URL\"; engine payload was \"$payload\"",
            WORD_AFTER_URL,
            highlightedWord(WORD_AFTER_URL, "payload=\"$payload\""),
        )
    }

    @Test
    fun everyRichLeafHighlightsItsOwnWord() {
        val entry = startSpeaking(RICH_BODY, richDocument())
        Log.i(TAG, "richSpokenText=\"${entry.text}\"")

        for (word in RICH_WORDS) {
            // Each of these words lives in a different sentence, so it belongs to
            // a different utterance with its own offset space. The queue submits
            // every chunk up front, so the one being spoken must be addressed by
            // index and reached by completing the utterances before it.
            val chunkIndex = engine.submitted.indexOfFirst { it.contains(word) }
            check(chunkIndex >= 0) { "fixture word '$word' missing from ${engine.submitted}" }
            val payload = engine.submitted[chunkIndex]
            val offset = payload.indexOf(word)
            engine.advanceTo(chunkIndex)
            engine.range(chunkIndex, offset, offset + word.length)
            composeRule.waitForIdle()
            assertEquals(
                "the marker did not land on \"$word\" in its rendered leaf",
                word,
                highlightedWord(word, "word=\"$word\" chunk=$chunkIndex payload=\"$payload\" offset=$offset"),
            )
        }
    }

    /** A partially scrolled code line reaches the left and right edges of its rounded block. */
    @Test
    fun midwayThroughCodeBothViewportEdgesReachTheBlock() {
        val source = "directory/".repeat(16) + "ending.md"
        val code = MarkdownBlockFfi.CodeBlock(MarkdownCodeBlockKindFfi.FENCED, "", source)
        var textCoordinates: LayoutCoordinates? = null
        composeRule.setContent {
            WhiteNoiseTheme {
                MarkdownMessageBody(
                    document = MarkdownDocumentFfi(listOf(code), false, byteArrayOf()),
                    modifier = Modifier.width(240.dp).testTag("markdown-code-viewport"),
                    ttsSentenceLayoutReporter = { _, _, _, coordinates -> textCoordinates = coordinates },
                )
            }
        }

        val block = composeRule.onNodeWithTag("markdown-code-viewport").fetchSemanticsNode().boundsInWindow
        val text = composeRule.onNodeWithText(source)
        val range = text.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue(range.maxValue() > 0f)
        text.performSemanticsAction(SemanticsActions.ScrollBy) { scroll ->
            assertTrue(scroll(range.maxValue() / 2f, 0f))
        }
        composeRule.runOnIdle {
            assertTrue(range.value() > 0f && range.value() < range.maxValue())
            val visibleText = checkNotNull(textCoordinates).boundsInWindow()
            assertEquals(block.left, visibleText.left, 1f)
            assertEquals(block.right, visibleText.right, 1f)
        }
    }

    /**
     * The characters the rendered word marker currently covers.
     *
     * A leaf publishes `word ?: sentence` as its primary range. Match the
     * expected rendered word directly: a one-word inline-code leaf can
     * legitimately have identical word and sentence ranges.
     */
    private fun highlightedWord(
        expected: String,
        diagnostic: String = "",
    ): String {
        val candidates =
            composeRule
                .onRoot(useUnmergedTree = true)
                .fetchSemanticsNode()
                .descendants()
                .filter { it.config.getOrNull(TtsReadAloudHighlightRangeKey) != null }
        val leaf =
            candidates.firstOrNull { node ->
                val range = node.config.getOrNull(TtsReadAloudHighlightRangeKey) ?: return@firstOrNull false
                node.text().substring(range.first, range.last + 1) == expected
            }
        assertNotNull(
            "no leaf carried the expected word range; $diagnostic candidates=" +
                candidates.joinToString { node ->
                    val primary = node.config.getOrNull(TtsReadAloudHighlightRangeKey)
                    val sentence = node.config.getOrNull(TtsReadAloudSentenceHighlightRangeKey)
                    "\"${node.text()}\" primary=$primary sentence=$sentence"
                },
            leaf,
        )
        val range = checkNotNull(leaf!!.config.getOrNull(TtsReadAloudHighlightRangeKey))
        return leaf.text().substring(range.first, range.last + 1)
    }

    private fun startSpeaking(
        body: String,
        document: MarkdownDocumentFfi,
    ): TtsSpeakableEntry {
        val record = speakableRecord(body, document, messageIdHex = MESSAGE_ID)
        val entry = projectSpeakableEntry(record, document)
        composeRule.mountTtsTimelineRow(record, controller, appState)
        check(appState.ttsController.speak(listOf(entry), Locale.US))
        composeRule.waitForIdle()
        return entry
    }

    /** "See <url> for details." with the URL as its own autolink label. */
    private fun omittedUrlDocument() =
        MarkdownDocumentFfi(
            truncated = false,
            blankLinesBefore = byteArrayOf(),
            blocks =
                listOf(
                    MarkdownBlockFfi.Paragraph(
                        inlines =
                            listOf(
                                MarkdownInlineFfi.Text("See "),
                                MarkdownInlineFfi.Link(
                                    dest = OMITTED_URL,
                                    title = null,
                                    children = listOf(MarkdownInlineFfi.Text(OMITTED_URL)),
                                    classification = MarkdownLinkDestinationKindFfi.WEB,
                                    verdict =
                                        MarkdownLinkVerdictFfi.External(
                                            OMITTED_URL,
                                            null,
                                            emptyList(),
                                        ),
                                ),
                                MarkdownInlineFfi.Text(" for $WORD_AFTER_URL."),
                            ),
                    ),
                ),
        )

    private companion object {
        const val TAG = "WnTtsRich"
        val MESSAGE_ID = "0a" + "00".repeat(31)

        const val OMITTED_URL = "https://example.com/a/rather/long/path/that/is/never/spoken"
        const val WORD_AFTER_URL = "details"
        const val OMITTED_URL_BODY = "See $OMITTED_URL for $WORD_AFTER_URL."
        val RICH_WORDS = listOf("Release", "bright", "code", "link", "First", "quoted")
    }
}
