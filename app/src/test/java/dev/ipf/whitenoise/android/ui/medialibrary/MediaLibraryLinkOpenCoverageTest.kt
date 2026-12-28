package dev.ipf.whitenoise.android.ui.medialibrary

import android.app.Application
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkConfirmationReasonFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownLinkDisplayHostFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.RuntimeProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.mainKotlinFiles
import dev.ipf.whitenoise.android.mainSource
import dev.ipf.whitenoise.android.media.MediaInventory
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.projectedTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.record
import dev.ipf.whitenoise.android.ui.linkFixture
import dev.ipf.whitenoise.android.ui.markdownSafeDisplayText
import dev.ipf.whitenoise.android.ui.mdAutolink
import dev.ipf.whitenoise.android.ui.mdParagraphDoc
import dev.ipf.whitenoise.android.ui.parsedOpenableMarkdownLink
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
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
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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
        val messages = urls.mapIndexed { index, url -> linkMessage("link-$index", url, index.toULong() + 1uL) }
        val tiles = linkTiles(messages)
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

    /** A retained link opens the same warning as in chat, with its whole destination and no message to go to. */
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
                urlSections = listOf(MediaMonthSection(0, listOf(IndexedValue(0, entry)), ZoneId.systemDefault())),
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
        val initial = linkTiles(listOf(removed, kept))
        var tiles by mutableStateOf(initial)
        composeRule.setUiOtherContent {
            UrlLibraryTab(tiles, rememberLazyListState(), fixture.state, onJumpToMessage = {})
        }
        composeRule.onNodeWithText("example.com").performClick()
        composeRule.onNodeWithText("Open external link?").assertIsDisplayed()
        composeRule.runOnIdle {
            tiles = linkTiles(listOf(removed, kept, newer))
        }
        composeRule.onNodeWithText("Open external link?").assertIsDisplayed()
        composeRule.runOnIdle {
            tiles = linkTiles(listOf(kept, newer))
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

    /** The Details probe's link is usable as soon as its library opens, while older history is still loading. */
    @Test fun linksRemainUsableWhileTheFullHistoryReadAwaitsOlderPages() {
        val group = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP)
        val controller = ConversationController(fixture.state, group, startOnConstruction = false)
        val newest = recentLinkPage(group.groupIdHex)
        val older =
            record(group.groupIdHex, "01", 10uL)
                .copy(contentTokens = mdParagraphDoc(mdAutolink("https://old.example/page")))
        val pages = SharedLinksHistoryFixture(newest, TimelinePageFfi(listOf(older), false, false))
        val jumped = mutableListOf<String>()
        fixture.onTimelineMessages = pages::page
        try {
            composeRule.setUiOtherContent {
                SharedLinksTestRoute(controller, fixture.state) { jumped += it }
            }
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("Shared in chat").fetchSemanticsNodes().isNotEmpty()
            }
            pages.holdFullRead()
            composeRule.onNodeWithText("Shared in chat").performClick()
            // Polling the latch alone doesn't deliver the state change to composition.
            composeRule.waitForIdle()
            composeRule.waitUntil(5_000) { pages.fullReadStarted.count == 0L }
            composeRule.onNodeWithText("new.example").assertIsDisplayed()
            val loading = "Loading shared content…"
            composeRule.onNodeWithText("recent-1.example").assertIsNotDisplayed()
            composeRule
                .onNodeWithText(loading)
                .assertIsDisplayed()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            pages.releaseFullRead.countDown()
            composeRule.waitUntil(5_000) { pages.olderPageStarted.count == 0L }
            composeRule.onNodeWithText("new.example").assertIsDisplayed()
            composeRule.onAllNodesWithText("Go to message").onFirst().performClick()
            assertEquals(listOf("03"), jumped)
            pages.releaseOlderPage.countDown()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText(loading).fetchSemanticsNodes().isEmpty()
            }
            composeRule.onNodeWithText("new.example").assertIsDisplayed()
            composeRule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("old.example"))
            composeRule.onNodeWithText("old.example").assertIsDisplayed()
        } finally {
            pages.close()
            controller.onCleared()
        }
    }

    /** A fallback to Links starts its history without changing the last chosen attachment tab. */
    @Test fun attachmentTabsDeferTheFullHistoryUntilLinksOpens() {
        val group = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP)
        val controller = ConversationController(fixture.state, group, startOnConstruction = false)
        val older =
            record(group.groupIdHex, "01", 10uL)
                .copy(contentTokens = mdParagraphDoc(mdAutolink("https://old.example/page")))
        val pages =
            SharedLinksHistoryFixture(recentLinkPage(group.groupIdHex), TimelinePageFfi(listOf(older), false, false))
        fixture.onTimelineMessages = pages::page
        val initialCategories = setOf(AttachmentCategoryFfi.IMAGE, AttachmentCategoryFfi.AUDIO)
        var attachmentCategories by mutableStateOf(initialCategories)
        val media = composeRule.onNodeWithTag("shared.category.Media")
        val voice = composeRule.onNodeWithTag("shared.category.Voice")
        val links = composeRule.onNodeWithTag("shared.category.Links")
        try {
            composeRule.setUiOtherContent {
                SharedLinksTestRoute(controller, fixture.state, attachmentCategories) {}
            }
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("Shared in chat").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("Shared in chat").performClick()
            media.assertIsSelected()
            // The Links tab moves the tabs after it, so a tap must wait for it.
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithTag("shared.category.Links").fetchSemanticsNodes().isNotEmpty()
            }
            pages.holdFullRead()
            voice.performClick().assertIsSelected()
            val startedOnAttachmentTab = pages.fullReadStarted.await(500, TimeUnit.MILLISECONDS)
            assertFalse("Attachment tabs started the full scan", startedOnAttachmentTab)

            composeRule.runOnIdle { attachmentCategories = emptySet() }
            // Polling the latch alone doesn't deliver the state change to composition.
            composeRule.waitForIdle()
            composeRule.waitUntil(5_000) { pages.fullReadStarted.count == 0L }
            composeRule.onNodeWithText("new.example").assertIsDisplayed()
            pages.releaseFullRead.countDown()
            composeRule.waitUntil(5_000) { pages.olderPageStarted.count == 0L }
            composeRule.runOnIdle { attachmentCategories = initialCategories }
            voice.assertIsSelected()
            links.performClick().assertIsSelected()
            pages.releaseOlderPage.countDown()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("Loading shared content…").fetchSemanticsNodes().isEmpty()
            }
            composeRule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("old.example"))
            composeRule.onNodeWithText("old.example").assertIsDisplayed()
            assertEquals(1, pages.fullReadCount)
        } finally {
            pages.close()
            controller.onCleared()
        }
    }

    /** Details never reads past the newest page while an attachment offers Shared; an open Shared page does. */
    @Test fun detailsReadOnlyTheNewestPageWhileAnAttachmentOffersShared() {
        val group = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP)
        val controller = ConversationController(fixture.state, group, startOnConstruction = false)
        controller.timeline = listOf(loadedPhoto())
        val history = NewestPageWithoutLinks(group.groupIdHex)
        fixture.onTimelineMessages = history::page
        var categories by mutableStateOf<Set<AttachmentCategoryFfi>?>(null)
        try {
            composeRule.setUiOtherContent { SharedLinksTestRoute(controller, fixture.state, categories) {} }
            awaitShared()
            settleReads()
            assertEquals("Details with a loaded photo, before the native categories", 0, history.olderReads.get())
            composeRule.runOnIdle { categories = emptySet() }
            settleReads()
            assertEquals("a loaded photo that the categories do not list yet", 0, history.olderReads.get())
            composeRule.runOnIdle { categories = setOf(AttachmentCategoryFfi.IMAGE) }
            settleReads()
            composeRule.onNodeWithText("Shared in chat").assertIsDisplayed()
            assertEquals("Details with an attachment", 0, history.olderReads.get())

            composeRule.onNodeWithText("Shared in chat").performClick()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithTag("shared.category.Links").fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue("Shared looks for older links", history.olderReads.get() > 0)

            composeRule.onNodeWithTag("shared.category.Links").performClick()
            settleReads()
            val readsInShared = history.olderReads.get()
            composeRule.onNodeWithContentDescription("Back").performClick()
            composeRule.onNodeWithText("Shared in chat").assertIsDisplayed()
            settleReads()
            assertEquals("Details after Shared", readsInShared, history.olderReads.get())
        } finally {
            controller.onCleared()
        }
    }

    /** Pages of custom emoji can delay the native categories; a recent link offers Shared without them. */
    @Test fun recentLinkOffersSharedBeforeTheAttachmentCategoriesAreKnown() {
        val group = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP)
        val controller = ConversationController(fixture.state, group, startOnConstruction = false)
        val reads = AtomicInteger()
        fixture.onTimelineMessages = {
            reads.incrementAndGet()
            recentLinkPage(group.groupIdHex)
        }
        var categories by mutableStateOf<Set<AttachmentCategoryFfi>?>(null)
        try {
            composeRule.setUiOtherContent { SharedLinksTestRoute(controller, fixture.state, categories) {} }
            awaitShared()
            settleReads()
            assertEquals("the probe stops at the first page with a link", 1, reads.get())
            composeRule.runOnIdle { categories = emptySet() }
            settleReads()
            composeRule.onNodeWithText("Shared in chat").assertIsDisplayed()
            assertEquals("the finished scan keeps the same probe", 1, reads.get())

            // A failed first category read reports every category, which must not drop a link that is already known.
            composeRule.runOnIdle { categories = AttachmentCategoryFfi.entries.toSet() }
            settleReads()
            composeRule.onNodeWithText("Shared in chat").performClick()
            composeRule.onNodeWithTag("shared.category.Links").assertIsDisplayed()
            assertEquals("the known link needs no other read", 1, reads.get())
        } finally {
            controller.onCleared()
        }
    }

    /** Without a recent link, the rest of a long chat is read only once no attachment turns out to offer Shared. */
    @Test fun olderLinkPagesWaitUntilTheAttachmentCategoriesAreKnownToBeEmpty() {
        val group = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP)
        val controller = ConversationController(fixture.state, group, startOnConstruction = false)
        val history = NewestPageWithoutLinks(group.groupIdHex)
        fixture.onTimelineMessages = history::page
        var categories by mutableStateOf<Set<AttachmentCategoryFfi>?>(null)
        try {
            composeRule.setUiOtherContent { SharedLinksTestRoute(controller, fixture.state, categories) {} }
            composeRule.waitUntil(5_000) { history.newestReads.get() > 0 }
            settleReads()
            assertEquals("before the attachment answer", 0, history.olderReads.get())
            composeRule.runOnIdle { categories = setOf(AttachmentCategoryFfi.IMAGE) }
            awaitShared()
            settleReads()
            assertEquals("a photo already offers the row", 0, history.olderReads.get())
            composeRule.runOnIdle { categories = emptySet() }
            settleReads()
            awaitShared()
            assertEquals("the search goes on to the page with a link", 1, history.olderReads.get())
        } finally {
            controller.onCleared()
        }
    }

    /** A failed lookup offers every attachment tab but found no attachment, so older links are still searched for. */
    @Test fun olderLinksAreFoundWhenTheAttachmentLookupFailed() {
        val group = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP)
        val controller = ConversationController(fixture.state, group, startOnConstruction = false)
        val history = NewestPageWithoutLinks(group.groupIdHex)
        fixture.onTimelineMessages = history::page
        var known by mutableStateOf(false)
        try {
            composeRule.setUiOtherContent {
                SharedLinksTestRoute(controller, fixture.state, AttachmentCategoryFfi.entries.toSet(), known) {}
            }
            awaitShared()
            composeRule.waitUntil(5_000) { history.olderReads.get() == 1 }
            composeRule.runOnIdle { known = true }
            settleReads()
            assertEquals("a found attachment needs no older page", 1, history.olderReads.get())
        } finally {
            controller.onCleared()
        }
    }

    /** Links can appear before Voice while a finger is on Voice. Lifting it must not open Links. */
    @Test fun aLinksTabThatAppearsDuringATapOnVoiceIsNotOpened() {
        val group = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP)
        val controller = ConversationController(fixture.state, group, startOnConstruction = false)
        val page = NewestPageWithoutLinks(group.groupIdHex)
        val release = CountDownLatch(1)
        fixture.onTimelineMessages = { query ->
            if (query.before != null) check(release.await(20, TimeUnit.SECONDS))
            page.page(query)
        }
        val categories = setOf(AttachmentCategoryFfi.IMAGE, AttachmentCategoryFfi.AUDIO)
        val links = composeRule.onNodeWithTag("shared.category.Links")
        try {
            composeRule.setUiOtherContent { SharedLinksTestRoute(controller, fixture.state, categories) {} }
            awaitShared()
            composeRule.onNodeWithText("Shared in chat").performClick()
            val voiceTab = composeRule.onNodeWithTag("shared.category.Voice").fetchSemanticsNode()
            val voice = voiceTab.boundsInRoot.center
            links.assertDoesNotExist()
            composeRule.onRoot().performTouchInput { down(voice) }
            release.countDown()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithTag("shared.category.Links").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onRoot().performTouchInput { up() }
            composeRule.waitForIdle()
            links.assertIsNotSelected()
        } finally {
            release.countDown()
            controller.onCleared()
        }
    }

    /** A link that arrives while the attachment answer is pending is on the newest page, so it shows at once. */
    @Test fun aNewLinkOffersSharedBeforeTheAttachmentCategoriesAreKnown() {
        val group = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP)
        val controller = ConversationController(fixture.state, group, startOnConstruction = false)
        val history = NewestPageWithoutLinks(group.groupIdHex)
        fixture.onTimelineMessages = history::page
        val events = Channel<MarmotEventFfi>(Channel.UNLIMITED).also { fixture.runtimeEvents = it }
        try {
            composeRule.setUiOtherContent { SharedLinksTestRoute(controller, fixture.state, null) {} }
            composeRule.waitUntil(5_000) { history.newestReads.get() > 0 }
            settleReads()
            composeRule.onNodeWithText("Shared in chat").assertDoesNotExist()
            history.newest = recentLinkPage(group.groupIdHex)
            events.trySend(newMessage(group.groupIdHex, history.newest.messages.last()))
            awaitShared()
            assertEquals("no older page is read for it", 0, history.olderReads.get())
        } finally {
            controller.onCleared()
        }
    }

    /**
     * A new link can wake the reader in the same frame that replaces it, here because the attachment answer arrives.
     * The next reader must then read, or the link would stay missing until another message.
     */
    @Test fun aWakeupTakenByTheReplacedReaderIsNotLost() {
        val group = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP)
        val controller = ConversationController(fixture.state, group, startOnConstruction = false)
        val history = NewestPageWithoutLinks(group.groupIdHex)
        history.newest = recentLinkPage(group.groupIdHex)
        fixture.onTimelineMessages = history::page
        val events = Channel<MarmotEventFfi>().also { fixture.runtimeEvents = it }
        var categories by mutableStateOf<Set<AttachmentCategoryFfi>?>(null)
        val link = history.newest.messages.last()
        try {
            composeRule.setUiOtherContent {
                val known = categories
                SharedLinksTestRoute(controller, fixture.state, known) {}
                if (known != null) {
                    // The observer takes the second event only after it has sent the wakeup for the first.
                    events.sendNow(newMessage(group.groupIdHex, link))
                    events.sendNow(newMessage("other-chat", link))
                }
            }
            awaitShared()
            settleReads()
            val before = history.newestReads.get()
            composeRule.runOnIdle { categories = emptySet() }
            // Polling the count alone doesn't deliver the state change to composition.
            composeRule.waitForIdle()
            composeRule.waitUntil(5_000) { history.newestReads.get() > before }
        } finally {
            controller.onCleared()
        }
    }

    /** Hands [event] to the waiting observer without leaving the composition. */
    private fun Channel<MarmotEventFfi>.sendNow(event: MarmotEventFfi) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!trySend(event).isSuccess) {
            check(System.nanoTime() < deadline) { "The observer is not waiting for an event" }
            Thread.sleep(5)
        }
    }

    /** When the last attachment goes, older links are searched for the first time; the row must not leave meanwhile. */
    @Test fun sharedStaysWhileLinksAreReadAfterTheLastAttachmentGoes() {
        assertSharedStaysAfterTheLastAttachmentGoes(setOf(AttachmentCategoryFfi.IMAGE))
    }

    /** The same holds when the photo goes before the native categories are known. */
    @Test fun sharedStaysWhenTheLoadedPhotoGoesBeforeTheCategoriesAreKnown() {
        assertSharedStaysAfterTheLastAttachmentGoes(null)
    }

    /** Removes the only photo while the native categories are [known], then holds the search for an older link. */
    private fun assertSharedStaysAfterTheLastAttachmentGoes(known: Set<AttachmentCategoryFfi>?) {
        val group = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP)
        val controller = ConversationController(fixture.state, group, startOnConstruction = false)
        controller.timeline = listOf(loadedPhoto())
        val history = NewestPageWithoutLinks(group.groupIdHex)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture.onTimelineMessages = { query ->
            if (query.before != null) {
                started.countDown()
                check(release.await(20, TimeUnit.SECONDS))
            }
            history.page(query)
        }
        var categories by mutableStateOf(known)
        try {
            composeRule.setUiOtherContent { SharedLinksTestRoute(controller, fixture.state, categories) {} }
            awaitShared()
            settleReads()
            assertEquals("no older page is read while the photo offers the row", 1L, started.count)
            composeRule.runOnIdle { controller.timeline = emptyList() }
            settleReads()
            composeRule.onNodeWithText("Shared in chat").assertIsDisplayed()
            composeRule.runOnIdle { categories = emptySet() }
            settleReads()
            assertTrue("the older search starts", started.await(5, TimeUnit.SECONDS))
            composeRule.onNodeWithText("Shared in chat").assertIsDisplayed()
            release.countDown()
            settleReads()
            composeRule.onNodeWithText("Shared in chat").assertIsDisplayed()
        } finally {
            release.countDown()
            controller.onCleared()
        }
    }

    /** The runtime event for a [message] that has just arrived. */
    private fun newMessage(
        groupId: String,
        message: TimelineMessageRecordFfi,
    ): MarmotEventFfi {
        val change = TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.NEW_MESSAGE, message)
        val account = requireNotNull(fixture.state.activeAccountRef)
        val update =
            TimelineProjectionUpdateFfi(groupId, emptyList(), listOf(change), null, ChatListUpdateTriggerFfi.NEW_GROUP)
        return MarmotEventFfi.ProjectionUpdated(RuntimeProjectionUpdateFfi("ff".repeat(32), account, update))
    }

    /** A chat whose newest page has no link while the page before it does. */
    private inner class NewestPageWithoutLinks(
        private val groupId: String,
    ) {
        val newestReads = AtomicInteger()
        val olderReads = AtomicInteger()

        @Volatile var newest =
            TimelinePageFfi(listOf(record(groupId, "31", 90uL)), hasMoreBefore = true, hasMoreAfter = false)

        fun page(query: TimelineMessageQueryFfi): TimelinePageFfi {
            if (query.before == null) {
                newestReads.incrementAndGet()
                return newest
            }
            olderReads.incrementAndGet()
            return recentLinkPage(groupId).copy(hasMoreBefore = false)
        }
    }

    /** A loaded message with one photo. */
    private fun loadedPhoto(): TimelineMessage {
        val message = projectedTimelineMessage(timelineAppMessage("loaded-photo", 40uL))
        val media = MessageAttachments.acceptedOutcomes(listOf(MediaDownloadIntegrationFixture.reference(1)))
        return message.copy(projected = requireNotNull(message.projected).copy(media = media))
    }

    /** Waits until Details offers its Shared row. */
    private fun awaitShared() =
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Shared in chat").fetchSemanticsNodes().isNotEmpty()
        }

    /** Lets a history read that composition started reach the fixture. */
    private fun settleReads() {
        repeat(5) {
            composeRule.waitForIdle()
            Thread.sleep(50)
        }
    }

    /** Details must look again once its only known link expires, or a retained link would stay missing. */
    @Test fun expiryOfTheOnlyDetailsLinkReadsTheNewestPageAgain() {
        val group = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP)
        val controller = ConversationController(fixture.state, group, startOnConstruction = false)
        val newestPageReads = AtomicInteger()
        fixture.onTimelineMessages = {
            // Set the deadline during the read so a slow start can't deliver a link that has already expired.
            val expiresAt =
                (System.currentTimeMillis() / 1_000L + 2L).toULong().takeIf { newestPageReads.incrementAndGet() == 1 }
            val link =
                record(group.groupIdHex, "01", 10uL, expiresAt = expiresAt)
                    .copy(contentTokens = mdParagraphDoc(mdAutolink("https://disappearing.example/page")))
            TimelinePageFfi(listOf(link), hasMoreBefore = false, hasMoreAfter = false)
        }
        try {
            composeRule.setUiOtherContent { SharedLinksTestRoute(controller, fixture.state) {} }
            composeRule.waitUntil(10_000) {
                composeRule.waitForIdle()
                newestPageReads.get() == 2
            }
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText("Shared in chat").fetchSemanticsNodes().isNotEmpty()
            }
        } finally {
            controller.onCleared()
        }
    }

    /** Fills more than one viewport while keeping the newest message easy to identify. */
    private fun recentLinkPage(groupId: String): TimelinePageFfi {
        val precedingLinks =
            (1..16).map { index ->
                record(groupId, (index + 3).toString(16).padStart(2, '0'), (index + 12).toULong())
                    .copy(contentTokens = mdParagraphDoc(mdAutolink("https://recent-$index.example/page")))
            }
        val newest =
            record(groupId, "03", 30uL).copy(contentTokens = mdParagraphDoc(mdAutolink("https://new.example/page")))
        return TimelinePageFfi(precedingLinks + newest, hasMoreBefore = true, hasMoreAfter = false)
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

    /** The Links tab's rows for [messages], oldest first, read as chat history the way the app reads them. */
    private fun linkTiles(messages: List<TimelineMessageRecordFfi>): SharedMediaTiles {
        val page = TimelinePageFfi(messages, hasMoreBefore = false, hasMoreAfter = false)
        val links = runBlocking { readSharedLinkHistory(MediaDownloadIntegrationFixture.GROUP, emptySet()) { page } }
        val urls = links.map { it.entry }
        return buildVisibleSharedMediaTiles(emptyList(), null, emptySet(), emptySet(), 100uL).copy(
            urls = urls,
            urlSections = groupIntoMonthSections(urls.withIndex().toList()) { it.value.recordedAt },
        )
    }

    private fun linkMessage(
        id: String,
        url: String,
        recordedAt: ULong,
    ): TimelineMessageRecordFfi {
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
        return record(MediaDownloadIntegrationFixture.GROUP, id, recordedAt).copy(contentTokens = body)
    }
}
