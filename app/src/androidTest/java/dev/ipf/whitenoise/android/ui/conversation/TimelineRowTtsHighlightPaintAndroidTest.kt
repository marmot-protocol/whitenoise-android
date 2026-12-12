package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.RICH_BODY
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.ReplayEngine
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.SENDER_NAME
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.appState
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.captureFrame
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.group
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.mountTtsTimelineRow
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.projectSpeakableEntry
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.richDocument
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.speakableRecord
import dev.ipf.whitenoise.android.ui.conversation.TtsHighlightPlacementFixtures.timelineMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsReadAloudHighlightRangeKey
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsReadAloudSentenceHighlightRangeKey
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/**
 * The device counterpart of `TimelineRowTtsHighlightPaintTest`.
 *
 * Robolectric renders text through a simulated layout engine, so a highlight
 * whose geometry degenerates only under real font metrics stays invisible to
 * the JVM suite. This runs the same three shapes on a device, where
 * [androidx.compose.ui.text.TextLayoutResult] reports the measurements the
 * painter actually consumes.
 *
 * Every gate between
 * [dev.ipf.whitenoise.android.audio.tts.TtsController] and the leaf painter can
 * drop that paint while semantics, progress, and every range assertion stay
 * green. This drives a real controller passage through the production timeline
 * row and compares rendered pixels, so a highlight that never reaches the
 * screen fails here.
 */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class TimelineRowTtsHighlightPaintAndroidTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val engine = ReplayEngine()
    private lateinit var appState: WhiteNoiseAppState
    private lateinit var controller: ConversationController

    @Before
    fun setUp() {
        appState = appState(context)
        controller = ConversationController(appState = appState, initialGroup = group(name = "Read-aloud paint group"))
        appState.ttsController.attachEngine(engine)
    }

    @Test
    fun speakingPassagePaintsSentenceAndWordHighlightThroughTheProductionRow() {
        val record = speakableRecord(BODY, messageIdHex = MESSAGE_A)
        val entry = projectSpeakableEntry(record)

        composeRule.mountTtsTimelineRow(record, controller, appState)
        val idlePixels = renderedPixels()

        check(appState.ttsController.speak(listOf(entry), Locale.US))
        composeRule.waitForIdle()
        val sentencePixels = renderedPixels()
        val sentenceDiagnostics = seamDiagnostics()

        engine.range(chunkIndex = 0, start = WORD_START, end = WORD_END)
        composeRule.waitForIdle()
        val wordPixels = renderedPixels()
        val wordDiagnostics = seamDiagnostics()

        assertTrue(
            "Starting read-aloud painted nothing: the rendered row is pixel-identical to the idle row. " +
                "Seam state: $sentenceDiagnostics",
            changedPixelCount(idlePixels, sentencePixels) > 0,
        )
        assertTrue(
            "An engine word range painted nothing: the rendered row is unchanged by the active word. " +
                "Seam state: $wordDiagnostics",
            changedPixelCount(sentencePixels, wordPixels) > 0,
        )
    }

    @Test
    fun speakingPassagePaintsHighlightThroughRichMarkdownLeaves() {
        val record = speakableRecord(RICH_BODY, richDocument(), messageIdHex = MESSAGE_B)
        val entry = projectSpeakableEntry(record)

        composeRule.mountTtsTimelineRow(record, controller, appState)
        val idlePixels = renderedPixels()

        check(appState.ttsController.speak(listOf(entry), Locale.US))
        composeRule.waitForIdle()
        val speakingPixels = renderedPixels()
        val diagnostics = seamDiagnostics()

        assertTrue(
            "Read-aloud on a rich Markdown message painted nothing. Seam state: $diagnostics",
            changedPixelCount(idlePixels, speakingPixels) > 0,
        )
    }

    @Test
    fun collapsedBodyRevealsAndHighlightsSentencesBeyondItsCutoff() {
        val body = (1..LONG_BODY_LINES).joinToString("\n") { "Sentence $it about bright things." }
        val record = speakableRecord(body, messageIdHex = MESSAGE_C)
        val entry = projectSpeakableEntry(record)
        composeRule.setContent {
            val item = timelineMessage(record)
            WhiteNoiseTheme {
                LazyColumn(Modifier.fillMaxWidth().height(320.dp)) {
                    item(key = item.record.messageIdHex) {
                        TtsHighlightTimelineRow(item, controller, appState, collapseLongMessages = true)
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val readMore = composeRule.onNodeWithText(context.getString(R.string.message_read_more))
        readMore.assertExists()
        check(appState.ttsController.speak(listOf(entry), Locale.US))
        composeRule.waitForIdle()
        readMore.assertDoesNotExist()
        composeRule.runOnIdle {
            appState.ttsController.seekToSentence(entry.messageIdHex, LONG_BODY_LINES - 1, entry.projectionId)
        }
        composeRule.waitForIdle()
        val range =
            composeRule
                .onNodeWithText(body, useUnmergedTree = true)
                .fetchSemanticsNode()
                .config
                .getOrNull(TtsReadAloudSentenceHighlightRangeKey)
        assertTrue("The formerly hidden sentence must carry a highlight", range != null && !range.isEmpty())
        assertEquals("Sentence $LONG_BODY_LINES about bright things.", body.substring(range!!.first, range.last + 1))
        appState.ttsController.pause()
        composeRule.waitForIdle()
        readMore.assertDoesNotExist()
    }

    /**
     * Names the first seam that dropped the highlight. The progress tag proves
     * the passage cleared the bubble's message and projection identity gate;
     * the semantics range proves the projection resolver produced a rendered
     * highlight for a leaf.
     */
    private fun seamDiagnostics(): String {
        val passageState = appState.ttsController.state.value
        val progressPresent =
            runCatching {
                composeRule
                    .onNodeWithTag("tts-read-aloud-progress", useUnmergedTree = true)
                    .fetchSemanticsNode()
            }.isSuccess
        val highlightRange =
            runCatching {
                composeRule
                    .onNodeWithText("bright", substring = true, useUnmergedTree = true)
                    .fetchSemanticsNode()
                    .config
                    .getOrNull(TtsReadAloudHighlightRangeKey)
            }.getOrNull()
        return "controllerState=${passageState::class.simpleName} " +
            "controllerPassage=${(passageState as? TtsState.Speaking)?.passage} " +
            "projectionGatePassed=$progressPresent " +
            "renderedHighlightRange=$highlightRange"
    }

    /**
     * A frame with one colour in it is a broken capture, not a rendered row:
     * the harness draws text on a bubble, so a real frame always holds several.
     * Native capture can fail transiently under load, and reporting that as
     * "painted nothing" would accuse the production code of this suite's own
     * flakiness. Retry once, then say plainly which one happened.
     */
    private fun renderedPixels(): IntArray {
        repeat(2) { attempt ->
            val pixels = composeRule.captureFrame(useUnmergedTree = false).pixels
            if (pixels.any { it != pixels[0] }) return pixels
            if (attempt == 0) composeRule.waitForIdle()
        }
        throw AssertionError(
            "Capture produced a uniform frame twice, so no rendering was observed at all. " +
                "This is a capture failure, not a missing highlight.",
        )
    }

    private fun changedPixelCount(
        before: IntArray,
        after: IntArray,
    ): Int {
        if (before.size != after.size) return maxOf(before.size, after.size)
        var changed = 0
        before.indices.forEach { index -> if (before[index] != after[index]) changed += 1 }
        return changed
    }

    private companion object {
        const val BODY = "Hello bright world."
        val MESSAGE_A = "05" + "00".repeat(31)
        val MESSAGE_B = "06" + "00".repeat(31)
        val MESSAGE_C = "07" + "00".repeat(31)
        const val LONG_BODY_LINES = 90

        // "bright" inside the engine payload, which carries the "Alice: "
        // sender announcement in front of the message body.
        val WORD_START = "$SENDER_NAME: ".length + BODY.indexOf("bright")
        val WORD_END = WORD_START + "bright".length
    }
}
