package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.RuntimeProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.projectedTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchTestFixtures.record
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.channels.Channel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * How far back Details and Shared look for links. Each test mounts the production history owner over pages of chat
 * messages and counts what it reads.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class SharedLinkReachTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val fixture = MediaDownloadIntegrationFixture()

    /** Cancels fixture transfers and removes its private temporary cache. */
    @After
    fun tearDown() {
        fixture.close()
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

    /** Shared found links on an older page. A change to another message must not leave Details without them. */
    @Test fun olderLinksStayWhenAnotherMessageChanges() {
        val group = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP)
        val controller = ConversationController(fixture.state, group, startOnConstruction = false)
        val history = NewestPageWithoutLinks(group.groupIdHex)
        fixture.onTimelineMessages = history::page
        val events = Channel<MarmotEventFfi>(Channel.UNLIMITED).also { fixture.runtimeEvents = it }
        val categories = setOf(AttachmentCategoryFfi.IMAGE)

        /** Waits for the read of the newest page that a change starts. */
        fun awaitNewestRead(after: Int) {
            composeRule.waitUntil(5_000) {
                composeRule.waitForIdle()
                history.newestReads.get() > after
            }
            settleReads()
        }

        /** Opens Shared, which offers Links once a link is found, and goes back to Details. */
        fun visitShared() {
            composeRule.onNodeWithText("Shared in chat").performClick()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithTag("shared.category.Links").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithContentDescription("Back").performClick()
            settleReads()
        }
        try {
            composeRule.setUiOtherContent { SharedLinksTestRoute(controller, fixture.state, categories) {} }
            awaitShared()
            visitShared()
            assertEquals("Shared searches for the older link", 1, history.olderReads.get())

            val edit = TimelineUpdateTriggerFfi.MESSAGE_EDITED_OR_REPROJECTED
            val beforeEdit = history.newestReads.get()
            events.trySend(changedMessage(group.groupIdHex, history.newest.messages.last(), edit))
            awaitNewestRead(after = beforeEdit)
            visitShared()
            assertEquals("the edit kept the older link", 1, history.olderReads.get())

            val beforeRemoval = history.newestReads.get()
            composeRule.runOnIdle { controller.deletedMessageIds = setOf("44".repeat(32)) }
            awaitNewestRead(after = beforeRemoval)
            assertEquals("Details reads no older page after a removal", 1, history.olderReads.get())
            visitShared()
            assertEquals("Shared searches again after a removal", 2, history.olderReads.get())
        } finally {
            controller.onCleared()
        }
    }

    /** A link can be edited out while no event arrives, so an older link found before that is searched for again. */
    @Test fun olderLinksAreSearchedAgainAfterEventsWereMissed() {
        val group = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP)
        val controller = ConversationController(fixture.state, group, startOnConstruction = false)
        val history = NewestPageWithoutLinks(group.groupIdHex)
        fixture.onTimelineMessages = history::page
        val events = Channel<MarmotEventFfi>().also { fixture.runtimeEvents = it }
        val linksTab = { composeRule.onAllNodesWithTag("shared.category.Links").fetchSemanticsNodes() }
        try {
            composeRule.setUiOtherContent {
                SharedLinksTestRoute(controller, fixture.state, setOf(AttachmentCategoryFfi.IMAGE)) {}
            }
            awaitShared()
            composeRule.onNodeWithText("Shared in chat").performClick()
            composeRule.waitUntil(5_000) { linksTab().isNotEmpty() }
            composeRule.onNodeWithContentDescription("Back").performClick()
            settleReads()

            val before = history.newestReads.get()
            history.older = listOf(record(group.groupIdHex, "32", 80uL))
            fixture.runtimeEvents = Channel()
            events.close()
            composeRule.waitUntil(10_000) {
                composeRule.mainClock.advanceTimeBy(500)
                history.newestReads.get() > before
            }
            settleReads()
            composeRule.onNodeWithText("Shared in chat").performClick()
            settleReads()
            assertEquals("Shared searches again", 2, history.olderReads.get())
            assertTrue("The withdrawn link is no longer offered", linksTab().isEmpty())
        } finally {
            controller.onCleared()
        }
    }

    /** A chat with a photo and no link searches all of its history once, then only checks for a link that is new. */
    @Test fun aSearchThatFoundNoLinkIsNotRepeated() {
        val group = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP)
        val controller = ConversationController(fixture.state, group, startOnConstruction = false)
        controller.timeline = listOf(loadedPhoto())
        val history = NewestPageWithoutLinks(group.groupIdHex, older = listOf(record(group.groupIdHex, "32", 80uL)))
        fixture.onTimelineMessages = history::page
        val categories = setOf(AttachmentCategoryFfi.IMAGE)
        try {
            composeRule.setUiOtherContent { SharedLinksTestRoute(controller, fixture.state, categories) {} }
            awaitShared()
            settleReads()
            val newestReads = history.newestReads.get()
            assertEquals("Details reads no older page", 0, history.olderReads.get())
            repeat(3) {
                composeRule.onNodeWithText("Shared in chat").performClick()
                settleReads()
                assertEquals("older reads of the only search", 1, history.olderReads.get())
                composeRule.onNodeWithContentDescription("Back").performClick()
                settleReads()
            }
            assertTrue("each visit checks the newest page", history.newestReads.get() >= newestReads + 3)

            // The event stream skipped the chat's first link.
            history.newest = recentLinkPage(group.groupIdHex)
            composeRule.onNodeWithText("Shared in chat").performClick()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithTag("shared.category.Links").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals("the new link needs no older page", 1, history.olderReads.get())
        } finally {
            controller.onCleared()
        }
    }

    /** The loaded photo is briefly unlisted while its tiles are built again, which must not start another search. */
    @Test fun rebuildingTheTilesOfALoadedPhotoReadsNothing() {
        val group = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP)
        val controller = ConversationController(fixture.state, group, startOnConstruction = false)
        controller.timeline = listOf(loadedPhoto())
        val history = NewestPageWithoutLinks(group.groupIdHex)
        fixture.onTimelineMessages = history::page
        try {
            composeRule.setUiOtherContent { SharedLinksTestRoute(controller, fixture.state, emptySet()) {} }
            awaitShared()
            settleReads()
            val reads = history.newestReads.get()
            repeat(5) { round ->
                // An equal list would not build the tiles again.
                composeRule.runOnIdle { controller.timeline = listOf(loadedPhoto(at = 41uL + round.toUInt())) }
                settleReads()
            }
            assertEquals("reads of the newest page", reads, history.newestReads.get())
            assertEquals("reads of older pages", 0, history.olderReads.get())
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

    /** Here the categories are known to be empty first, and the tiles without the photo are still being built. */
    @Test fun sharedStaysWhenTheCategoriesEmptyBeforeTheLoadedPhotoGoes() {
        assertSharedStaysAfterTheLastAttachmentGoes(emptySet())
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
    ) = changedMessage(groupId, message, TimelineUpdateTriggerFfi.NEW_MESSAGE)

    /** The runtime event for a [message] that [trigger] has changed. */
    private fun changedMessage(
        groupId: String,
        message: TimelineMessageRecordFfi,
        trigger: TimelineUpdateTriggerFfi,
    ): MarmotEventFfi {
        val change = TimelineMessageChangeFfi.Upsert(trigger, message)
        val account = requireNotNull(fixture.state.activeAccountRef)
        val update =
            TimelineProjectionUpdateFfi(groupId, emptyList(), listOf(change), null, ChatListUpdateTriggerFfi.NEW_GROUP)
        return MarmotEventFfi.ProjectionUpdated(RuntimeProjectionUpdateFfi("ff".repeat(32), account, update))
    }

    /** A chat whose newest page has no link while the page before it does. */
    private inner class NewestPageWithoutLinks(
        private val groupId: String,
        @Volatile var older: List<TimelineMessageRecordFfi> = recentLinkPage(groupId).messages,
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
            return TimelinePageFfi(older, hasMoreBefore = false, hasMoreAfter = false)
        }
    }

    /** A loaded message with one photo. */
    private fun loadedPhoto(at: ULong = 40uL): TimelineMessage {
        val message = projectedTimelineMessage(timelineAppMessage("loaded-photo", at))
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
}
