package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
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
        val layouts = mutableListOf<TextLayoutResult>()
        val match = composeRule.onNodeWithText(needle, substring = true, useUnmergedTree = true)
        match.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val presented = layout.layoutInput.text
        val emphasis = presented.spanStyles.single { it.item.fontWeight == FontWeight.Bold }
        assertEquals(needle, presented.text.substring(emphasis.start, emphasis.end))
        val visibleEnd = layout.getLineEnd(layout.lineCount - 1, visibleEnd = true)
        assertTrue("The full matched phrase must be visible", visibleEnd >= emphasis.end)
        val results = composeRule.onNodeWithTag("results")
        val matchBottom = match.getUnclippedBoundsInRoot().bottom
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
        const val CLIPPED_SNIPPET = "…said gm before sunrise and then we left"
    }
}
