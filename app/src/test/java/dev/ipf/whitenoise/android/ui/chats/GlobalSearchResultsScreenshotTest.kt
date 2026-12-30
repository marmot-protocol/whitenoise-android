package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.ChatListMessageSearch
import dev.ipf.whitenoise.android.core.SnippetHighlight
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsScaledTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** Global message results (#1944) across themes, RTL with large text, and their loading, empty and error states. */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class GlobalSearchResultsScreenshotTest : ShotsComposeV2Test() {
    /** Several matches, two from one chat, with highlight, attachment and filter-only rows, in light. */
    @Test fun resultsLight() = capture("results_light", ended())

    /** The same results in dark. */
    @Test fun resultsDark() = capture("results_dark", ended(), dark = true)

    /** The same results in AMOLED. */
    @Test fun resultsAmoled() = capture("results_amoled", ended(), dark = true, amoled = true)

    /** The same results right-to-left at double font scale on a narrow screen. */
    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h780dp-mdpi")
    fun resultsLargeRtl() = capture("results_large_rtl", ended(), largeRtl = true)

    /** The reported left-clipped mention shows its hydrated label and the exact matched phrase. */
    @Test
    fun recoveredMentionLight() {
        val needle = "mention snippet verification ping"
        captureMention("recovered_mention_light", "Sam", needle, " $needle")
    }

    /** A wide label leaves space for the actual match on the compact, large-text RTL row. */
    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h780dp-mdpi")
    fun wideMentionKeepsMatchLargeRtl() {
        val prose = " the little hill is still a small trail just beyond the bend by the stream this afternoon."
        captureMention(
            "wide_mention_match_large_rtl",
            "Wren Willow Winters Withington of Westwood Walking Club",
            "trail",
            prose,
            largeRtl = true,
        )
    }

    /** A short match stays whole at every row width, including where the second line would cut through it. */
    @Test
    fun relabeledShortMatchStaysWholeAtEveryWidth() = assertShortMatchWholeAtEveryWidth(wideMention(SHORT_MATCH))

    /** The same widths at double font scale, right-to-left. */
    @Test
    fun relabeledShortMatchStaysWholeAtEveryWidthLargeRtl() {
        assertShortMatchWholeAtEveryWidth(wideMention(SHORT_MATCH), largeRtl = true)
    }

    /** The last word of a long message without a mention stays whole at the same widths. */
    @Test
    fun plainShortMatchStaysWholeAtEveryWidth() = assertShortMatchWholeAtEveryWidth(plainMatchAtTheEnd())

    /** The same message at double font scale, right-to-left. */
    @Test
    fun plainShortMatchStaysWholeAtEveryWidthLargeRtl() {
        assertShortMatchWholeAtEveryWidth(plainMatchAtTheEnd(), largeRtl = true)
    }

    /** The whole result row for that message shows the match on the compact, large-text RTL screen. */
    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h780dp-mdpi")
    fun plainMatchAtTheEndLargeRtlRow() {
        val rows = listOf(row("m5", "Alice", "Hiking crew", "10:42", plainMatchAtTheEnd()))
        capture("plain_match_at_the_end_large_rtl", ended(), rows = rows, largeRtl = true)
        assertTrue("The whole match must be visible", matchIsVisible(SHORT_MATCH))
    }

    /** A short match the second line would cut through gets that line to itself. */
    @Test
    fun partialWordMatchLight() = captureShortMatch("partial_word_match_light", PARTIAL_WORD_WIDTH)

    /** The same at double font scale, right-to-left, in dark. */
    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h780dp-mdpi")
    fun partialWordMatchLargeRtlDark() {
        val name = "partial_word_match_large_rtl_dark"
        captureShortMatch(name, PARTIAL_WORD_LARGE_WIDTH, largeRtl = true, dark = true)
    }

    /** A match that fits a line, but leaves no room for an ellipsis after it, shows whole without the text after it. */
    @Test
    fun matchLeavingNoRoomForAnEllipsisStaysWhole() {
        val start = TIGHT_SENTENCE.indexOf(TIGHT_MATCH)
        val snippet = SnippetHighlight(TIGHT_SENTENCE, start, start + TIGHT_MATCH.length)
        composeRule.setContent { SnippetFixture(snippet, TIGHT_MATCH_WIDTH) }
        assertTrue("The whole match must be visible", matchIsVisible(TIGHT_MATCH))
        val line = layoutOf(TIGHT_MATCH).layoutInput.text.text
        assertEquals("the text after the match makes way for it", TIGHT_MATCH, line)
        val baseline = "src/test/snapshots/global_search_results_tight_match.png"
        composeRule.onNodeWithTag("results").captureRoboImage(baseline)
    }

    /** A match ending before a combining accent keeps the accent on its last letter when the suffix is trimmed. */
    @Test
    fun trimmedMatchKeepsTheAccentOnItsLastLetter() {
        val accented = TIGHT_MATCH + COMBINING_ACUTE
        val text = TIGHT_SENTENCE.replace(TIGHT_MATCH, accented)
        val start = text.indexOf(TIGHT_MATCH)
        val snippet = SnippetHighlight(text, start, start + TIGHT_MATCH.length)
        composeRule.setContent { SnippetFixture(snippet, TIGHT_MATCH_WIDTH) }
        val line = layoutOf(TIGHT_MATCH).layoutInput.text
        assertEquals("the accent stays on the last matched letter", accented, line.text)
        val emphasis = line.spanStyles.single { it.item.fontWeight == FontWeight.Bold }
        assertEquals("only the match is highlighted", TIGHT_MATCH, line.text.substring(emphasis.start, emphasis.end))
    }

    /** A match starting inside a joined emoji gives the second line the whole emoji. */
    @Test
    fun matchInsideAJoinedEmojiStartsTheLineAtTheWholeEmoji() {
        val text = "@Wren Willow Winters Withington $FAMILY_EMOJI by the stream"
        val start = text.indexOf(MIDDLE_PERSON)
        val snippet = SnippetHighlight(text, start, start + MIDDLE_PERSON.length)
        composeRule.setContent { SnippetFixture(snippet, MIN_SNIPPET_WIDTH) }
        val line = layoutOf(MIDDLE_PERSON).layoutInput.text.text
        assertTrue("the second line starts with the whole emoji: $line", line.startsWith(FAMILY_EMOJI))
    }

    /** A match too long for one line keeps the two-line paragraph, which shows more of it than one line would. */
    @Test
    fun longMatchKeepsTheTwoLineParagraph() {
        val snippet = wideMention(LONG_MATCH)
        composeRule.setContent { SnippetFixture(snippet, LONG_MATCH_WIDTH) }
        val layout = layoutOf(LONG_MATCH)
        assertEquals("one paragraph holds the mention and the match", snippet.text, layout.layoutInput.text.text)
        assertEquals(2, layout.lineCount)
        composeRule.onNodeWithTag("results").captureRoboImage("src/test/snapshots/global_search_results_long_match.png")
    }

    /** The first batch is still reading. */
    @Test fun loadingLight() = capture("loading_light", loading(), rows = emptyList())

    /** The first body matches are visible while the filename read is still in flight. */
    @Test
    fun firstBodyMatchesLight() {
        val rows = sampleRows().take(2)
        capture("first_body_matches_light", loading().copy(firstBodyMatches = rows.map { it.result }), rows = rows)
    }

    /** A later batch failed: loaded rows stay and the boundary offers a retry. */
    @Test fun failureDark() = capture("failure_dark", failed(), dark = true)

    @Test fun emptyLight() = capture("empty_light", ended(), rows = emptyList(), filterCount = 2)

    /** Several batches showed nothing, so reading older messages waits for the user. */
    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h780dp-mdpi")
    fun sparseLargeRtl() =
        capture(
            "sparse_large_rtl",
            GlobalSearchResultsState(1, batches = 3, emptyBatches = GLOBAL_SEARCH_AUTO_EMPTY_BATCHES),
            rows = emptyList(),
            filterCount = 1,
            largeRtl = true,
        )

    /** Sweeps the production snippet across narrow widths and checks the laid-out text, not its semantics string. */
    private fun assertShortMatchWholeAtEveryWidth(
        snippet: SnippetHighlight,
        largeRtl: Boolean = false,
    ) {
        var width by mutableStateOf(MIN_SNIPPET_WIDTH)
        composeRule.setContent { SnippetFixture(snippet, width, largeRtl = largeRtl) }
        val cut =
            (MIN_SNIPPET_WIDTH..MAX_SNIPPET_WIDTH).filterNot {
                width = it
                composeRule.waitForIdle()
                matchIsVisible(SHORT_MATCH)
            }
        assertEquals("widths in dp that cut the match", emptyList<Int>(), cut)
    }

    /** Captures the reported sentence at a width where its short match used to be cut mid-word. */
    private fun captureShortMatch(
        name: String,
        width: Int,
        largeRtl: Boolean = false,
        dark: Boolean = false,
    ) {
        composeRule.setContent { SnippetFixture(wideMention(SHORT_MATCH), width, largeRtl, dark) }
        assertTrue("The whole match must be visible", matchIsVisible(SHORT_MATCH))
        composeRule.onNodeWithTag("results").captureRoboImage("src/test/snapshots/global_search_results_$name.png")
    }

    /** Renders one snippet at [width] with the production renderer. */
    @Composable
    private fun SnippetFixture(
        snippet: SnippetHighlight,
        width: Int,
        largeRtl: Boolean = false,
        dark: Boolean = false,
    ) {
        ShotsScaledTheme(
            darkTheme = dark,
            fontScale = if (largeRtl) 2f else 1f,
            layoutDirection = if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
        ) {
            Surface(modifier = Modifier.width(width.dp).testTag("results")) {
                GlobalSearchResultSnippet(snippet)
            }
        }
    }

    /** The reported sentence, with its mention already relabeled and [needle] highlighted. */
    private fun wideMention(needle: String): SnippetHighlight {
        val text = "@Wren Willow Winters Withington trail just beyond the bend by the stream"
        val start = text.indexOf(needle)
        return SnippetHighlight(text, start, start + needle.length)
    }

    /** The snippet search builds for a long message without a mention whose last word is the match. */
    private fun plainMatchAtTheEnd() = checkNotNull(ChatListMessageSearch.buildSnippet(PLAIN_MESSAGE, SHORT_MATCH))

    /** Whether the laid-out lines of the node holding [needle] reach the end of its bold range. */
    private fun matchIsVisible(needle: String): Boolean {
        val layout = layoutOf(needle)
        val presented = layout.layoutInput.text
        val emphasis = presented.spanStyles.single { it.item.fontWeight == FontWeight.Bold }
        return layout.getLineEnd(layout.lineCount - 1, visibleEnd = true) >= emphasis.end
    }

    /** The drawn text containing [needle], not the whole snippet that a match on its own line gives TalkBack. */
    private fun drawnText(needle: String): SemanticsNodeInteraction {
        val isDrawn = SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)
        return composeRule.onNode(hasText(needle, substring = true) and isDrawn, useUnmergedTree = true)
    }

    /** The text layout of the drawn text containing [needle]. */
    private fun layoutOf(needle: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        drawnText(needle).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    /** A finished generation with no older rows. */
    private fun ended() = GlobalSearchResultsState(generation = 1, batches = 1, endReached = true)

    private fun loading(): GlobalSearchResultsState {
        val request = GlobalSearchPageRequest(generation = 1, sequence = 0, cursor = null, seenKeys = emptySet())
        return GlobalSearchResultsState(generation = 1, inFlight = request)
    }

    /** A generation whose later batch failed after one loaded. */
    private fun failed() = GlobalSearchResultsState(generation = 1, batches = 1, failed = true)

    /** Captures the same timeline admission and hydrated label that feed the Messages result list. */
    private fun captureMention(
        name: String,
        label: String,
        needle: String,
        prose: String,
        largeRtl: Boolean = false,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = ChatRowPortFixtures.draftMentionState(context)
        app.setContactNickname(ChatRowPortFixtures.DRAFT_MENTION_ACCOUNT_HEX, label)
        val text = "@${ChatRowPortFixtures.DRAFT_MENTION_NPUB}$prose"
        val record = GlobalSearchTestFixtures.record(group = "group-1", id = "mention", at = 1uL, text = text)
        val result =
            checkNotNull(GlobalSearchResultsQuery(needle).admit(record, hiddenIds = { emptySet() }, nowMillis = 0L))
        val row = GlobalSearchResultPresentation(result, "Alice", "Hiking crew", timeLabel = "10:42")
        val content = GlobalSearchResultsContent(ended(), listOf(row), appState = app)
        val width = if (largeRtl) 320.dp else 360.dp
        val height = if (largeRtl) 320.dp else 240.dp
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = false,
                fontScale = if (largeRtl) 2f else 1f,
                layoutDirection = if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                Surface(modifier = Modifier.width(width).height(height).testTag("results")) {
                    LazyColumn { globalSearchResultItems(content) }
                }
            }
        }
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodes(hasText("@$label", substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        val layout = layoutOf(needle)
        val presented = layout.layoutInput.text
        val emphasis = presented.spanStyles.single { it.item.fontWeight == FontWeight.Bold }
        assertEquals(needle, presented.text.substring(emphasis.start, emphasis.end))
        val visibleEnd = layout.getLineEnd(layout.lineCount - 1, visibleEnd = true)
        assertTrue("The full matched phrase must be visible", visibleEnd >= emphasis.end)
        val results = composeRule.onNodeWithTag("results")
        val matchBottom = drawnText(needle).getUnclippedBoundsInRoot().bottom
        assertTrue("The capture includes the full text node", matchBottom <= results.getUnclippedBoundsInRoot().bottom)
        results.captureRoboImage("src/test/snapshots/global_search_results_$name.png")
    }

    @Suppress("LongParameterList")
    private fun capture(
        name: String,
        state: GlobalSearchResultsState,
        rows: List<GlobalSearchResultPresentation> = sampleRows(),
        filterCount: Int = 0,
        dark: Boolean = false,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
    ) {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = dark,
                amoled = amoled,
                fontScale = if (largeRtl) 2f else 1f,
                layoutDirection = if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                Surface(
                    modifier =
                        Modifier.width(if (largeRtl) 320.dp else 360.dp).height(680.dp).testTag("results"),
                ) {
                    LazyColumn {
                        globalSearchResultItems(
                            GlobalSearchResultsContent(state = state, rows = rows, filterCount = filterCount),
                        )
                    }
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(FRAME_MILLIS)
        composeRule.onNodeWithTag("results").captureRoboImage("src/test/snapshots/global_search_results_$name.png")
    }

    /** Four results: two matches from one chat, an attachment match and a filter-only match. */
    private fun sampleRows(): List<GlobalSearchResultPresentation> =
        listOf(
            row("m1", "Alice", "Hiking crew", "10:42", SnippetHighlight("gm everyone, ready for the trail?", 0, 2)),
            row("m2", "Bob", "Hiking crew", "09:15", SnippetHighlight(CLIPPED_SNIPPET, 6, 8)),
            row(
                "m3",
                "You",
                "Dana",
                "Yesterday",
                SnippetHighlight("gm! photos from the summit", 0, 2),
                GlobalSearchResultAttachment(GlobalSearchResultAttachmentKind.IMAGE, "summit.jpg", 3),
            ),
            row(
                "m4",
                "Carol",
                "Book club",
                "Mon",
                SnippetHighlight("Minutes for this week", 0, 0),
                GlobalSearchResultAttachment(GlobalSearchResultAttachmentKind.FILE, "minutes.pdf", 1),
            ),
        )

    @Suppress("LongParameterList")
    private fun row(
        id: String,
        sender: String,
        chat: String,
        time: String,
        snippet: SnippetHighlight,
        attachment: GlobalSearchResultAttachment? = null,
    ) = GlobalSearchResultPresentation(
        result =
            GlobalSearchResult(
                groupIdHex = chat.lowercase(),
                messageIdHex = id,
                senderIdHex = sender.lowercase().padEnd(64, '0'),
                timelineAt = 1uL,
                snippet = snippet,
                attachment = attachment,
            ),
        senderLabel = sender,
        chatTitle = chat,
        timeLabel = time,
    )

    private companion object {
        const val FRAME_MILLIS = 32L
        const val SHORT_MATCH = "trail"
        const val PLAIN_MESSAGE =
            "We can meet at the station in the morning, walk over the bridge by the mill and then follow the river trail"
        const val MIN_SNIPPET_WIDTH = 100
        const val MAX_SNIPPET_WIDTH = 260
        const val PARTIAL_WORD_WIDTH = 140
        const val PARTIAL_WORD_LARGE_WIDTH = 260
        const val TIGHT_SENTENCE = "@Wren Willow x interpretation at dawn"
        const val TIGHT_MATCH = "interpretation"
        const val TIGHT_MATCH_WIDTH = 96
        const val COMBINING_ACUTE = "\u0301"
        const val MIDDLE_PERSON = "\uD83D\uDC69"
        const val FAMILY_EMOJI = "\uD83D\uDC68\u200D$MIDDLE_PERSON\u200D\uD83D\uDC67"
        const val LONG_MATCH = "trail just beyond the bend by the stream"
        const val LONG_MATCH_WIDTH = 200
        const val CLIPPED_SNIPPET = "…said gm before sunrise and then we left"
    }
}
