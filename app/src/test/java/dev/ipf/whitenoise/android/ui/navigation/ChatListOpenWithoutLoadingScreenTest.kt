package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.height
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.NotificationScenario
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationJumpOutcome
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ConversationWindowUnchangedReason
import dev.ipf.whitenoise.android.state.EventCardConversationFixture
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.TimelinePageOutcome
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.awaitOpenedTimelineSubscriptionsClosed
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_INITIAL_LOADING_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_TOP_BAR_TAG
import dev.ipf.whitenoise.android.ui.conversation.ConversationScreen
import dev.ipf.whitenoise.android.ui.conversation.ConversationSurfaceState
import dev.ipf.whitenoise.android.ui.conversation.SEARCH_TARGET_RETRY_CHIP_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleRowTestTag
import dev.ipf.whitenoise.android.ui.conversation.nostr.noteBech32
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.absoluteValue

/**
 * Invariant gate for #4688: a chat-list tap opens the conversation route without waiting for the first page, the
 * transcript area stays blank (no `conversation.initial_loading` indicator) until the reveal is anchored, and the
 * reveal still lands at its owner (tail, oldest unread, search focus). A notification open keeps its overlay.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatListOpenWithoutLoadingScreenTest : NotificationRouteTimelinePresentationFixture() {
    /** A delayed first page for a read chat keeps the composer up with no indicator, then reveals at the tail. */
    @Test fun tailOpenWithDelayedPageStaysBlankThenReveals() {
        val rows = history()
        withDelayedPage(rows, unreadCount = 0) { open ->
            open.mount(chatListOpen = true)
            open.assertChromeWithoutIndicator()
            open.releasePage()
            open.awaitRevealed()
            composeRule
                .onNodeWithTag(messageBubbleRowTestTag(rows.last().messageIdHex), useUnmergedTree = true)
                .assertIsDisplayed()
            assertNoIndicator()
        }
    }

    /** An existing DM opened from a profile uses the same held-history presentation as a Chats row. */
    @Test fun profileDirectChatKeepsChromeWithoutLoaderWhileHistoryIsHeld() {
        val rows = history()
        withDelayedPage(rows, unreadCount = 0) { open ->
            val profileOpen = open.existingDirectChatProfileContext()
            open.mount(chatListOpen = profileOpen.chatListOpen, amoled = true)
            open.assertChromeWithoutIndicator()
            composeRule.onNodeWithTag(CONVERSATION_TOP_BAR_TAG).assertIsDisplayed()
            composeRule.onNode(hasSetTextAction()).assertIsDisplayed()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/profile_message_held_history_amoled.png")
            open.releasePage()
            open.awaitRevealed()
            composeRule
                .onNodeWithTag(messageBubbleRowTestTag(rows.last().messageIdHex), useUnmergedTree = true)
                .assertIsDisplayed()
        }
    }

    /** An unread chat reveals at its oldest unread row and never shows the loader while its page is late. */
    @Test fun oldestUnreadOpenWithDelayedPageStaysBlankThenRevealsAtTheUnreadBoundary() {
        val rows = history() + unreadRows()
        withDelayedPage(rows, unreadCount = UNREAD) { open ->
            open.mount(chatListOpen = true)
            open.assertChromeWithoutIndicator()
            open.releasePage()
            open.awaitRevealed()
            composeRule
                .onNodeWithTag(messageBubbleRowTestTag(FIRST_UNREAD_ID), useUnmergedTree = true)
                .assertIsDisplayed()
            assertNoIndicator()
        }
    }

    /** A search-result open lands on its focused message, with no loader while the page is late. */
    @Test fun searchFocusInTheFirstPageRevealsTheMatchWhileTheRouteIsMoving() {
        val rows = history()
        val match = rows[1].messageIdHex
        withDelayedPage(rows, unreadCount = 0) { open ->
            open.mount(chatListOpen = true, focusMessageId = match, focusFromSearch = true, routeInMotion = true)
            open.assertChromeWithoutIndicator()
            open.releasePage()
            open.awaitRevealed()
            composeRule.onNodeWithTag(messageBubbleRowTestTag(match), useUnmergedTree = true).assertIsDisplayed()
            assertNoIndicator()
        }
    }

    /** An older global hit owns the first reveal even after the latest page has been published and measured. */
    @Test fun olderSearchHitIsVisibleOnTheFirstRevealAfterItsHeldWindowArrives() {
        val older = history(count = SEARCH_WINDOW_ROWS)
        val match = older[older.size / 2].messageIdHex
        val latest = history(start = SEARCH_WINDOW_ROWS, count = SEARCH_WINDOW_ROWS)
        val jump = ConversationJumpOutcome.Window(TimelinePageOutcome.Advanced(timelinePage(*older.toTypedArray())))
        withDelayedPage(latest, unreadCount = 0, jumpOutcomes = listOf(jump)) { open ->
            open.mount(chatListOpen = true, focusMessageId = match, focusFromSearch = true)
            open.releasePage()
            open.awaitJumpRequested(attempt = 1)
            open.assertChromeWithoutIndicator()
            composeRule.mainClock.autoAdvance = false
            try {
                open.releaseJump(attempt = 1)
                open.awaitRevealed()
                composeRule.onNodeWithTag(messageBubbleRowTestTag(match), useUnmergedTree = true).assertIsDisplayed()
                assertNoIndicator()
            } finally {
                composeRule.mainClock.autoAdvance = true
            }
        }
    }

    /**
     * The window an older hit loads is laid out around that hit from its first measure, even while the route still
     * moves and centering has to wait. Its newest rows, where the list rested before, are never built (#5950). Once
     * the route rests, centering moves the hit by no more than its own height.
     */
    @Test fun olderSearchHitWindowIsNeverLaidOutAtTheOldPosition() {
        val older = history(count = SEARCH_WINDOW_ROWS)
        val match = older[older.size / 2].messageIdHex
        val latest = history(start = SEARCH_WINDOW_ROWS, count = SEARCH_WINDOW_ROWS)
        val jump = ConversationJumpOutcome.Window(TimelinePageOutcome.Advanced(timelinePage(*older.toTypedArray())))
        withDelayedPage(latest, unreadCount = 0, jumpOutcomes = listOf(jump)) { open ->
            open.mount(chatListOpen = true, focusMessageId = match, focusFromSearch = true, routeInMotion = true)
            open.releasePage()
            open.awaitJumpRequested(attempt = 1)
            val hit = composeRule.onNodeWithTag(messageBubbleRowTestTag(match), useUnmergedTree = true)
            composeRule.mainClock.autoAdvance = false
            try {
                open.releaseJump(attempt = 1)
                awaitCondition {
                    composeRule.mainClock.advanceTimeByFrame()
                    composeRule
                        .onAllNodesWithTag(messageBubbleRowTestTag(older.last().messageIdHex), useUnmergedTree = true)
                        .assertCountEquals(0)
                    val shown = hit.isDisplayed()
                    assertTrue("the first rows built are around the hit", shown || !composeRule.anyRowBuilt(older))
                    shown
                }
                val first = hit.getBoundsInRoot()
                composeRule.runOnUiThread { open.routeInMotion.value = false }
                open.awaitRevealed()
                composeRule.mainClock.autoAdvance = true
                hit.assertIsDisplayed()
                val moved = hit.getBoundsInRoot().top - first.top
                assertTrue("centering moved the hit by $moved", moved.value.absoluteValue <= first.height.value)
            } finally {
                composeRule.mainClock.autoAdvance = true
            }
        }
    }

    /** Whether any of [messages] has a row in the tree. */
    private fun ComposeTestRule.anyRowBuilt(messages: List<TimelineMessageRecordFfi>): Boolean {
        val tags = messages.map { messageBubbleRowTestTag(it.messageIdHex) }.toSet()
        val isRow =
            SemanticsMatcher("is one of the rows") { it.config.getOrNull(SemanticsProperties.TestTag) in tags }
        return onAllNodes(isRow, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    /** A search hit selected in the same still-blank pane takes over the first reveal. */
    @Test fun searchHitReplacingBlankOrdinaryOpenWaitsForItsWindow() {
        val older = history(count = SEARCH_WINDOW_ROWS)
        val match = older[older.size / 2].messageIdHex
        val latest = history(start = SEARCH_WINDOW_ROWS, count = SEARCH_WINDOW_ROWS)
        val jump = ConversationJumpOutcome.Window(TimelinePageOutcome.Advanced(timelinePage(*older.toTypedArray())))
        withDelayedPage(latest, unreadCount = 0, jumpOutcomes = listOf(jump)) { open ->
            open.mount(chatListOpen = true)
            open.assertChromeWithoutIndicator()
            open.replaceFocus(match)
            open.assertChromeWithoutIndicator()
            open.releasePage()
            open.awaitJumpRequested(attempt = 1)
            open.assertChromeWithoutIndicator()
            open.releaseJump(attempt = 1)
            open.awaitRevealed()
            composeRule.onNodeWithTag(messageBubbleRowTestTag(match), useUnmergedTree = true).assertIsDisplayed()
        }
    }

    /** Selecting, then reselecting a search result keeps the already drawn page visible during both reads. */
    @Test fun searchHitReplacingVisibleOrdinaryOpenDoesNotHideTheTranscript() {
        val latest = history(start = SEARCH_WINDOW_ROWS, count = SEARCH_WINDOW_ROWS)
        val missing = ConversationJumpOutcome.Missing
        withDelayedPage(latest, unreadCount = 0, jumpOutcomes = listOf(missing, missing)) { open ->
            open.mount(chatListOpen = true)
            open.releasePage()
            open.awaitRevealed()
            val latestRow =
                composeRule.onNodeWithTag(messageBubbleRowTestTag(latest.last().messageIdHex), useUnmergedTree = true)
            latestRow.captureToImage()
            open.replaceFocus(FIRST_UNREAD_ID)
            open.awaitJumpRequested(attempt = 1)
            composeRule.onNodeWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE).assertExists()
            latestRow.assertIsDisplayed()
            open.releaseJump(attempt = 1)
            open.replaceFocus(FIRST_UNREAD_ID)
            open.awaitJumpRequested(attempt = 2)
            composeRule.onNodeWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE).assertExists()
            latestRow.assertIsDisplayed()
            assertNoIndicator()
        }
    }

    /** Selecting a different hit in the open pane hands off the pending reveal to that hit. */
    @Test fun replacingPendingSearchHitKeepsFirstRevealWithTheNewHit() {
        val older = history(count = SEARCH_WINDOW_ROWS)
        val firstMatch = older.first().messageIdHex
        val nextMatch = older[older.size / 2].messageIdHex
        val latest = history(start = SEARCH_WINDOW_ROWS, count = SEARCH_WINDOW_ROWS)
        val jump = ConversationJumpOutcome.Window(TimelinePageOutcome.Advanced(timelinePage(*older.toTypedArray())))
        withDelayedPage(latest, unreadCount = 0, jumpOutcomes = listOf(jump, jump)) { open ->
            open.mount(chatListOpen = true, focusMessageId = firstMatch, focusFromSearch = true)
            open.releasePage()
            open.awaitJumpRequested(attempt = 1)
            open.assertChromeWithoutIndicator()
            open.replaceFocus(nextMatch)
            open.awaitJumpRequested(attempt = 2)
            open.assertChromeWithoutIndicator()
            open.releaseJump(attempt = 2)
            open.awaitRevealed()
            composeRule.onNodeWithTag(messageBubbleRowTestTag(nextMatch), useUnmergedTree = true).assertIsDisplayed()
        }
    }

    /** Replacing a pending search with an ordinary route allows the existing tail to reveal. */
    @Test fun replacingPendingSearchWithOrdinaryOpenRevealsTheTail() {
        val latest = history(count = SEARCH_WINDOW_ROWS)
        withDelayedPage(latest, unreadCount = 0, jumpOutcomes = listOf(ConversationJumpOutcome.Missing)) { open ->
            open.mount(chatListOpen = true, focusMessageId = FIRST_UNREAD_ID, focusFromSearch = true)
            open.releasePage()
            open.awaitJumpRequested(attempt = 1)
            open.assertChromeWithoutIndicator()
            open.replaceFocus(null)
            open.awaitRevealed()
            composeRule
                .onNodeWithTag(messageBubbleRowTestTag(latest.last().messageIdHex), useUnmergedTree = true)
                .assertIsDisplayed()
            assertNoIndicator()
        }
    }

    /** A failed first search opens the prior position and its Retry. The retry keeps that transcript visible. */
    @Test fun olderSearchHitFailureRevealsLatestPageAndRetryKeepsItVisible() {
        val older = history(count = SEARCH_WINDOW_ROWS)
        val match = older[older.size / 2].messageIdHex
        val latest = history(start = SEARCH_WINDOW_ROWS, count = SEARCH_WINDOW_ROWS)
        val timedOut =
            ConversationJumpOutcome.Window(
                TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.TIMED_OUT, current = null),
            )
        val succeeds = ConversationJumpOutcome.Window(TimelinePageOutcome.Advanced(timelinePage(*older.toTypedArray())))
        withDelayedPage(latest, unreadCount = 0, jumpOutcomes = listOf(timedOut, succeeds)) { open ->
            open.mount(chatListOpen = true, focusMessageId = match, focusFromSearch = true)
            open.releasePage()
            open.awaitJumpRequested(attempt = 1)
            open.assertChromeWithoutIndicator()
            open.releaseJump(attempt = 1)
            open.awaitRevealed()
            val latestRow =
                composeRule.onNodeWithTag(messageBubbleRowTestTag(latest.last().messageIdHex), useUnmergedTree = true)
            latestRow.assertIsDisplayed()
            composeRule.onNodeWithTag(SEARCH_TARGET_RETRY_CHIP_TAG).performClick()
            open.awaitJumpRequested(attempt = 2)
            composeRule.onNodeWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE).assertExists()
            latestRow.assertIsDisplayed()
            assertNoIndicator()
            open.releaseJump(attempt = 2)
            val searchHit = composeRule.onNodeWithTag(messageBubbleRowTestTag(match), useUnmergedTree = true)
            awaitCondition { searchHit.isDisplayed() }
        }
    }

    /** Without the chat-list flag, the same late page still shows the residual loader, as before. */
    @Test fun otherOpensKeepTheirLoadingIndicator() {
        withDelayedPage(history(), unreadCount = 0) { open ->
            open.mount(chatListOpen = false)
            composeRule.mainClock.advanceTimeBy(INDICATOR_WAIT_MILLIS)
            composeRule.onNodeWithTag(CONVERSATION_INITIAL_LOADING_TEST_TAG).assertExists()
            open.releasePage()
        }
    }

    /** Notification opens keep real chrome blank while a page is late, without a spinner (#5229). */
    @Test fun notificationOpenHidesLoadingOverlayWhilePageIsLate() {
        withDelayedPage(history(), unreadCount = 0) { open ->
            open.mount(chatListOpen = false, notificationOpenRequestId = 1L)
            composeRule.mainClock.advanceTimeBy(INDICATOR_WAIT_MILLIS)
            open.assertChromeWithoutIndicator()
            open.releasePage()
            open.awaitRevealed()
        }
    }

    /** A page held for its event cards reveals only after they warm, with no loader while it waits. */
    @Test fun eventCardOpenStaysBlankWhileCardsWarmThenReveals() {
        val blocked = CountDownLatch(1)
        val cardMessage = "d1".repeat(32)
        val fixture =
            EventCardConversationFixture(
                composeRule = composeRule,
                snapshotPage =
                    timelinePage(
                        timelineRecord(cardMessage, 1uL, plaintext = "nostr:${noteBech32("1".padStart(64, '0'))}"),
                    ),
                cacheRead = { blocked.await(GATE_SECONDS, TimeUnit.SECONDS) },
            )
        try {
            val chat =
                ChatListItem(
                    group = conversationTimelineTestGroup(),
                    latest = null,
                    otherMemberAccount = null,
                    memberCount = 1,
                    memberSnapshot = conversationTimelineMemberSnapshot(),
                    projection =
                        NotificationScenario.chatListRow(
                            groupIdHex = ConversationTimelineTestIds.GROUP_ID,
                            unreadCount = 0,
                        ),
                )
            composeRule.setContent {
                WhiteNoiseTheme {
                    ConversationScreen(
                        appState = fixture.appState,
                        chat = chat,
                        controller = fixture.controller,
                        onBack = {},
                        chatListOpen = true,
                    )
                }
            }
            fixture.awaitIdleCondition { fixture.controller.isHoldingInitialPageForEventCards }
            composeRule.mainClock.advanceTimeBy(INDICATOR_WAIT_MILLIS / 3)
            composeRule.onNode(hasSetTextAction()).assertExists()
            assertNoIndicator()
            blocked.countDown()
            fixture.awaitIdleCondition { fixture.controller.hasPublishedAuthoritativeTimeline }
            composeRule.waitUntil(WAIT_MILLIS) {
                composeRule
                    .onAllNodesWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            assertNoIndicator()
        } finally {
            blocked.countDown()
            fixture.close()
        }
    }

    /** An empty chat stays blank while its roster loads, then shows its empty state, never a spinner. */
    @Test fun emptyChatWithDelayedRosterStaysBlankThenShowsItsEmptyState() {
        val rosterGate = CompletableDeferred<Unit>()
        withDelayedPage(emptyList(), unreadCount = 0, rosterGate = rosterGate) { open ->
            open.mount(chatListOpen = true)
            open.releasePage()
            awaitConversationCondition { open.controller.hasPublishedAuthoritativeTimeline }
            composeRule.mainClock.advanceTimeBy(INDICATOR_WAIT_MILLIS)
            assertTrue("metadata still loading", open.controller.isLoading)
            assertNoIndicator()
            assertEquals(emptyList<String>(), shownEmptyCopies())
            rosterGate.complete(Unit)
            awaitConversationCondition { !open.controller.isLoading }
            composeRule.waitUntil(WAIT_MILLIS) { shownEmptyCopies().isNotEmpty() }
            assertNoIndicator()
        }
    }

    /** The empty-state titles on screen: the invite prompt or the plain empty message, whichever group state picks. */
    private fun shownEmptyCopies(): List<String> {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        return listOf(R.string.group_empty_only_you_title, R.string.no_messages_yet)
            .map(context::getString)
            .filter { copy ->
                composeRule.onAllNodesWithText(copy, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
    }

    private fun assertNoIndicator() {
        composeRule.onAllNodesWithTag(CONVERSATION_INITIAL_LOADING_TEST_TAG).assertCountEquals(0)
    }

    private fun history(
        count: Int = HISTORY,
        start: Int = 0,
    ): List<TimelineMessageRecordFfi> =
        (start until start + count).map { index ->
            timelineRecord(index.toString(16).padStart(2, '0').repeat(32), (index + 1).toULong(), "body $index")
        }

    private fun unreadRows(): List<TimelineMessageRecordFfi> =
        (0 until UNREAD).map { index ->
            val id = if (index == 0) FIRST_UNREAD_ID else (0xa0 + index).toString(16).repeat(32)
            timelineRecord(id, (HISTORY + 1 + index).toULong(), plaintext = "unread $index")
        }

    /** Builds a controller whose first page blocks until released, and runs [block] against its mounted screen. */
    private fun withDelayedPage(
        rows: List<TimelineMessageRecordFfi>,
        unreadCount: Int,
        rosterGate: CompletableDeferred<Unit>? = null,
        jumpOutcomes: List<ConversationJumpOutcome> = emptyList(),
        block: (DelayedOpen) -> Unit,
    ) {
        val gate = CountDownLatch(1)
        val timeline =
            ScriptedConversationTimelineSubscription(
                // This fixture controls exact jumps. Keep edge prefetch from replacing its short page.
                timelinePage(*rows.toTypedArray()),
                jumpOutcomes = jumpOutcomes.toMutableList(),
            )
        val jumpGates = List(jumpOutcomes.size) { CompletableDeferred<Unit>() }
        timeline.beforeSnapshotReply = { gate.await(GATE_SECONDS, TimeUnit.SECONDS) }
        timeline.beforeJumpReply = { jumpGates.getOrNull(timeline.jumpCallCount - 1)?.await() }
        val scripted = ScriptedConversationLiveSubscriptions(listOf(timeline), conversationTimelineTestGroup())
        val row =
            NotificationScenario.chatListRow(
                groupIdHex = ConversationTimelineTestIds.GROUP_ID,
                unreadCount = unreadCount,
                firstUnreadMessageIdHex = FIRST_UNREAD_ID.takeIf { unreadCount > 0 },
                lastReadMessageIdHex = rows.getOrNull(HISTORY - 1)?.messageIdHex.takeIf { unreadCount > 0 },
            )
        val harness = DirectNotificationConversationHarness(composeRule)
        val fixture =
            harness.create(
                scripted.subscriptions,
                row,
                groupRosterReader = { _, _ ->
                    rosterGate?.await()
                    conversationTimelineGroupRoster()
                },
            )
        val mounted = mutableStateOf(true)
        try {
            block(DelayedOpen(fixture, mounted, gate, timeline, jumpGates))
        } finally {
            gate.countDown()
            jumpGates.forEach { it.complete(Unit) }
            rosterGate?.complete(Unit)
            try {
                harness.dispose(fixture, mounted)
            } finally {
                awaitOpenedTimelineSubscriptionsClosed(scripted)
            }
        }
    }

    /** One mounted screen over a controller whose first page waits on [gate]. */
    private inner class DelayedOpen(
        private val fixture: DirectNotificationConversationFixture,
        private val mounted: androidx.compose.runtime.MutableState<Boolean>,
        private val gate: CountDownLatch,
        private val timeline: ScriptedConversationTimelineSubscription,
        private val jumpGates: List<CompletableDeferred<Unit>>,
    ) {
        val controller get() = fixture.controller
        private val focus = mutableStateOf<String?>(null)
        private val focusIsFromSearch = mutableStateOf(false)
        private val focusRequestId = mutableLongStateOf(0L)
        val routeInMotion = mutableStateOf(false)

        /** Takes the open context from the real shell action, which must distinguish all three profile entry paths. */
        fun existingDirectChatProfileContext(): ConversationOpenContext =
            composeRule.runOnIdle {
                val holder = MainShellStateHolder(fixture.appState, SavedStateHandle())
                try {
                    holder.chatsController(fixture.appState.activeAccountRef, fixture.appState.runtimeGeneration)
                    val open =
                        holder.profileOpenGroupAction(
                            surfaceState = ConversationSurfaceState(),
                            chatListReturnHeadSnap = mutableStateOf(ChatListReturnHeadSnapState.Unarmed),
                            commitExplicitConversationOpen = {},
                            clearPresentedProfile = {},
                        )
                    val row = requireNotNull(fixture.chat.projection)
                    val group =
                        fixture.chat.copy(projection = row.copy(conversationKind = ChatConversationKindFfi.GROUP))
                    val direct =
                        fixture.chat.copy(projection = row.copy(conversationKind = ChatConversationKindFfi.DIRECT))
                    open(group, false, null)
                    assertEquals(group, holder.selectedChat.value)
                    assertFalse("a group keeps the ordinary loader", holder.selectedChatOpenContext.value.chatListOpen)
                    open(direct, true, null)
                    assertEquals(direct, holder.selectedChat.value)
                    assertFalse(
                        "a newly created DM keeps the ordinary loader",
                        holder.selectedChatOpenContext.value.chatListOpen,
                    )
                    open(direct, false, null)
                    assertEquals(direct, holder.selectedChat.value)
                    holder.selectedChatOpenContext.value
                } finally {
                    holder.release()
                }
            }

        fun mount(
            chatListOpen: Boolean,
            focusMessageId: String? = null,
            focusFromSearch: Boolean = false,
            notificationOpenRequestId: Long = 0L,
            routeInMotion: Boolean = false,
            amoled: Boolean = false,
        ) {
            focus.value = focusMessageId
            focusIsFromSearch.value = focusFromSearch
            this.routeInMotion.value = routeInMotion
            composeRule.setContent {
                if (mounted.value) {
                    WhiteNoiseTheme(darkTheme = amoled || isSystemInDarkTheme(), amoled = amoled) {
                        ConversationScreen(
                            appState = fixture.appState,
                            chat = fixture.chat,
                            controller = fixture.controller,
                            onBack = {},
                            focusMessageId = focus.value,
                            focusFromSearch = focusIsFromSearch.value,
                            focusMessageRequestId = focusRequestId.longValue,
                            notificationOpenRequestId = notificationOpenRequestId,
                            chatListOpen = chatListOpen,
                            routeTransitionInProgress = this@DelayedOpen.routeInMotion.value,
                        )
                    }
                }
            }
        }

        fun replaceFocus(messageId: String?) {
            composeRule.runOnIdle {
                focus.value = messageId
                focusIsFromSearch.value = messageId != null
                focusRequestId.longValue += 1L
            }
        }

        /** The composer is usable and no indicator appears through well past both loader grace periods. */
        fun assertChromeWithoutIndicator() {
            composeRule.mainClock.advanceTimeBy(INDICATOR_WAIT_MILLIS)
            composeRule.onNode(hasSetTextAction()).assertExists()
            assertNoIndicator()
            assertEquals(
                "the transcript stays hidden until anchored",
                0,
                composeRule
                    .onAllNodesWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE)
                    .fetchSemanticsNodes()
                    .size,
            )
        }

        fun releasePage() = gate.countDown()

        fun awaitJumpRequested(attempt: Int) {
            awaitCondition(
                failureMessage = {
                    "Expected search window request $attempt; saw ${timeline.jumpCallCount}. " +
                        "Authoritative page=${controller.hasPublishedAuthoritativeTimeline}, " +
                        "rows=${controller.timeline.size}, load error=${controller.error != null}."
                },
            ) { timeline.jumpCallCount >= attempt }
        }

        fun releaseJump(attempt: Int) = jumpGates[attempt - 1].complete(Unit)

        fun awaitRevealed() {
            awaitCondition(
                failureMessage = {
                    "Transcript did not reveal. Authoritative page=${controller.hasPublishedAuthoritativeTimeline}, " +
                        "rows=${controller.timeline.size}, load error=${controller.error != null}."
                },
            ) {
                if (!composeRule.mainClock.autoAdvance) composeRule.mainClock.advanceTimeByFrame()
                composeRule
                    .onAllNodesWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
        }
    }

    private companion object {
        const val HISTORY = 12
        const val SEARCH_WINDOW_ROWS = 36
        const val UNREAD = 3
        const val INDICATOR_WAIT_MILLIS = 1_500L
        const val GATE_SECONDS = 30L
        const val WAIT_MILLIS = 10_000L
        val FIRST_UNREAD_ID = "e1".repeat(32)
    }
}
