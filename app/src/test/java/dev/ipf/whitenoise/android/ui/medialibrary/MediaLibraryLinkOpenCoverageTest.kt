package dev.ipf.whitenoise.android.ui.medialibrary

import android.app.Application
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkConfirmationReasonFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownLinkDisplayHostFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi
import dev.ipf.whitenoise.android.mainKotlinFiles
import dev.ipf.whitenoise.android.mainSource
import dev.ipf.whitenoise.android.media.MediaInventory
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.projectedTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.linkFixture
import dev.ipf.whitenoise.android.ui.markdownSafeDisplayText
import dev.ipf.whitenoise.android.ui.parsedOpenableMarkdownLink
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * The production Links tab lists only links the chat's link check accepts, and opens them only after the chat's
 * confirmation. Each test mounts the real tab over tiles built from message records.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class MediaLibraryLinkOpenCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val fixture = MediaDownloadIntegrationFixture()
    private val application = ApplicationProvider.getApplicationContext<Application>()

    /** Cancels fixture transfers and removes its private temporary cache. */
    @After
    fun tearDown() {
        fixture.close()
    }

    private fun showTab(vararg urls: String) {
        // MediaInventory caches URLs by message id and timestamps for the whole JVM, so ids must be unique per mount.
        val run = UUID.randomUUID()
        val messages = urls.mapIndexed { index, url -> linkMessage("link-$run-$index", url, index.toULong() + 1uL) }
        val tiles = buildVisibleSharedMediaTiles(messages, null, emptySet(), emptySet(), 100uL)
        composeRule.setUiOtherContent {
            UrlLibraryTab(
                tiles = tiles,
                listState = rememberLazyListState(),
                appState = fixture.state,
                onJumpToMessage = {},
            )
        }
    }

    private fun launchedUrl(): String? = shadowOf(application).nextStartedActivity?.data?.toString()

    @Test fun linksTheChatRefusesHaveNoRowAndAnOnlyRefusedTabIsEmpty() {
        val userInfo = "https://good.example@evil.example/path"
        val backslash = "https://good.example\\@evil.example/path"
        assertNull(parsedOpenableMarkdownLink(userInfo))
        assertNull(parsedOpenableMarkdownLink(backslash))
        showTab(userInfo, backslash)
        composeRule.onNodeWithText("No links yet").assertIsDisplayed()
        composeRule.onNodeWithText(markdownSafeDisplayText(userInfo)).assertDoesNotExist()
        composeRule.onNodeWithText(markdownSafeDisplayText(backslash)).assertDoesNotExist()
        assertNull(launchedUrl())
    }

    @Test fun refusedLinkNextToAnAcceptedOneLeavesOnlyTheAcceptedRow() {
        val refused = "https://good.example@evil.example/path"
        showTab(refused, "https://example.com/page")
        composeRule.onNodeWithText("example.com").assertIsDisplayed()
        composeRule.onNodeWithText(markdownSafeDisplayText(refused)).assertDoesNotExist()
        composeRule.onNodeWithText("evil.example").assertDoesNotExist()
    }

    @Test fun tappingAnOrdinaryRowConfirmsFirstAndLaunchesOnlyOnOpen() {
        showTab("https://example.com/page")
        composeRule.onNodeWithText("example.com").performClick()
        composeRule.onNodeWithText("Open external link?").assertIsDisplayed()
        composeRule.onNodeWithText("https://example.com").assertIsDisplayed()
        assertNull(launchedUrl())
        composeRule.onNodeWithText("Open").performClick()
        composeRule.waitForIdle()
        assertEquals("https://example.com/page", launchedUrl())
    }

    @Test fun internationalHostRowShowsAsciiAuthorityAndConfirmsBeforeLaunch() {
        val url = "https://bücher.example/path"
        assertNotNull(parsedOpenableMarkdownLink(url))
        showTab(url)
        composeRule.onNodeWithText("xn--bcher-kva.example").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("https://xn--bcher-kva.example").assertIsDisplayed()
        assertNull(launchedUrl())
        composeRule.onNodeWithText("Open").performClick()
        composeRule.waitForIdle()
        assertEquals("https://xn--bcher-kva.example/path", launchedUrl())
    }

    @Test fun retainedLinkShowsNativeWarningAndTheWholeDestination() {
        val host = MarkdownLinkDisplayHostFfi("xn--bcher-kva.example", "bücher.example")
        val destination = "https://${host.ascii}/" + "long-path/".repeat(60) + "last-segment"
        val verdict =
            MarkdownLinkVerdictFfi.External(
                destination,
                host,
                listOf(MarkdownLinkConfirmationReasonFfi.INTERNATIONALIZED_HOST),
            )
        val entry =
            MediaInventory.UrlEntry(
                "task-reply",
                "agent",
                10uL,
                destination,
                verdict,
                hasTranscriptDestination = false,
            )
        val tiles =
            emptySharedMediaTiles().copy(
                urls = listOf(entry),
                urlSections = listOf(MediaMonthSection(0, listOf(IndexedValue(0, entry)))),
            )
        composeRule.setUiOtherContent {
            UrlLibraryTab(tiles, rememberLazyListState(), fixture.state, onJumpToMessage = {})
        }
        composeRule.onNodeWithText("Go to message").assertDoesNotExist()
        composeRule.onNodeWithText(host.ascii).performClick()
        composeRule.onNodeWithText(host.unicode).assertIsDisplayed()
        composeRule.onNodeWithText("A domain uses international characters.").assertIsDisplayed()
        composeRule.onNodeWithText(destination).assertExists()
        assertNull(launchedUrl())
    }

    @Test fun cancellingTheConfirmationLaunchesNothing() {
        showTab("https://example.com/page")
        composeRule.onNodeWithText("example.com").performClick()
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.onNodeWithText("Open external link?").assertDoesNotExist()
        assertNull(launchedUrl())
    }

    /** An insertion keeps the dialog open, while removal of the tapped message withdraws it. */
    @Test fun confirmationSurvivesReorderingAndClosesWhenTheTappedRowIsWithdrawn() {
        val removed = linkMessage("removed", "https://example.com/removed", 1uL)
        val kept = linkMessage("kept", "https://example.net/kept", 2uL)
        val newer = linkMessage("newer", "https://example.com/removed", 3uL)
        val initial = buildVisibleSharedMediaTiles(listOf(removed, kept), null, emptySet(), emptySet(), 100uL)
        var tiles by mutableStateOf(initial)
        composeRule.setUiOtherContent {
            UrlLibraryTab(tiles, rememberLazyListState(), fixture.state, onJumpToMessage = {})
        }
        composeRule.onNodeWithText("example.com").performClick()
        composeRule.onNodeWithText("Open external link?").assertIsDisplayed()
        composeRule.runOnIdle {
            tiles = buildVisibleSharedMediaTiles(listOf(removed, kept, newer), null, emptySet(), emptySet(), 100uL)
        }
        composeRule.onNodeWithText("Open external link?").assertIsDisplayed()
        composeRule.runOnIdle {
            tiles = buildVisibleSharedMediaTiles(listOf(kept, newer), null, emptySet(), emptySet(), 100uL)
        }
        composeRule.onNodeWithText("Open external link?").assertDoesNotExist()
        composeRule.onNodeWithText("example.com").assertIsDisplayed()
        composeRule.onNodeWithText("example.net").assertIsDisplayed()
        assertNull(launchedUrl())
    }

    /** An unavailable history exposes retry and never announces that the chat has no links. */
    @Test fun failedSharedHistoryExposesRetry() {
        var retries = 0
        val tiles = emptySharedMediaTiles().copy(linkStatus = SharedLinkStatus(loading = false, retry = { retries++ }))
        composeRule.setUiOtherContent {
            UrlLibraryTab(tiles, rememberLazyListState(), fixture.state, onJumpToMessage = {})
        }
        composeRule.onNodeWithText("No links yet").assertDoesNotExist()
        composeRule.onNodeWithText("Retry").assertIsDisplayed().performClick()
        assertEquals(1, retries)
    }

    /** No library file may launch a message URL itself; the Links tab must use the shared opener. */
    @Test fun libraryLaunchesMessageUrlsOnlyThroughTheSharedOpener() {
        val sources = mainKotlinFiles("ui/medialibrary")
        assertTrue(sources.isNotEmpty())
        sources.forEach { file ->
            val text = file.readText()
            assertFalse("${file.name} launches ACTION_VIEW directly", "ACTION_VIEW" in text)
            assertFalse("${file.name} starts an activity directly", "startActivity(" in text)
        }
        val tab = mainSource("ui/medialibrary/MediaLibraryUrlTab.kt")
        assertTrue("openMarkdownLink(context, url)" in tab)
        assertTrue("rememberLibraryLinkOpener(tiles.urls)" in tab)
    }

    private fun linkMessage(
        id: String,
        url: String,
        recordedAt: ULong,
    ): TimelineMessage {
        val body =
            MarkdownDocumentFfi(
                truncated = false,
                blocks =
                    listOf(
                        MarkdownBlockFfi.Paragraph(
                            inlines =
                                listOf(
                                    linkFixture(
                                        dest = url,
                                        title = null,
                                        children = listOf(MarkdownInlineFfi.Text(url)),
                                        classification = MarkdownLinkDestinationKindFfi.WEB,
                                    ),
                                ),
                        ),
                    ),
                blankLinesBefore = ByteArray(0),
            )
        return projectedTimelineMessage(timelineAppMessage(id, recordedAt).copy(contentTokens = body))
    }
}
