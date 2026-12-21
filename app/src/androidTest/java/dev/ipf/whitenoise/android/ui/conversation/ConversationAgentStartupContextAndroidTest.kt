package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.InstalledConversationWindow
import dev.ipf.whitenoise.android.state.ScriptedConversationGroupStateSubscription
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.agentStartupRows
import dev.ipf.whitenoise.android.state.agentStartupWindow
import dev.ipf.whitenoise.android.state.conversationTestFrame
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.notificationChatListRow
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.chats.CHAT_LIST_HEAD_INPUT_GATE_MILLIS
import dev.ipf.whitenoise.android.ui.chats.CHAT_LIST_ROW_PLACEMENT_MAX_MILLIS
import dev.ipf.whitenoise.android.ui.common.ProvideWindowLayout
import dev.ipf.whitenoise.android.ui.navigation.MainShell
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Observes the first real Android transcript draw during conversation entry. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class ConversationAgentStartupContextAndroidTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** The first visible transcript already contains the widened context without waiting for a live update. */
    @Test
    fun coldOpenDrawsWiderAgentTranscriptAtLatest() {
        val activity = composeRule.activity
        val preferencesName = "agent-startup-${System.nanoTime()}"
        val fixture =
            composeRule.runOnUiThread {
                AgentStartupDrawFixture(activity, preferencesName)
            }
        val firstDraw = AtomicReference<ConversationTranscriptDraw?>()
        try {
            composeRule.runOnUiThread {
                ConversationTranscriptDrawProbe.observer = { draw ->
                    val drawsMessages = draw.visibleItemKeys.any { conversationAnchorMessageId(it) != null }
                    if (draw.controller === fixture.controller && drawsMessages) {
                        firstDraw.compareAndSet(null, draw)
                    }
                }
            }
            composeRule.setContent {
                ObserveStartupRootDraws(onAttached = fixture.controller::start)
                WhiteNoiseTheme {
                    ConversationScreen(fixture.appState, fixture.chat, fixture.controller, onBack = {})
                }
            }
            composeRule.waitUntil(timeoutMillis = 10_000) { firstDraw.get() != null }
            val draw = checkNotNull(firstDraw.get())
            assertEquals(listOf(50u, 200u), fixture.requestedRows.toList())
            assertEquals(fixture.expectedMessageIds, draw.messageIds)
            val newestItemKey = "msg:${fixture.expectedMessageIds.last()}"
            assertTrue("the newest message is painted at the latest edge", newestItemKey in draw.visibleItemKeys)
            assertEquals(0, fixture.first.backwardsCallCount + fixture.wider.backwardsCallCount)
        } finally {
            composeRule.runOnUiThread {
                ConversationTranscriptDrawProbe.observer = null
                fixture.controller.onCleared()
                activity.deleteSharedPreferences(preferencesName)
            }
        }
    }

    /** A Chats tap draws usable chrome while history waits, then paints both messages together at the tail. */
    @Test
    fun chatListTapWaitsForHistoryBeforeDrawingTheLatestBubble() {
        val activity = composeRule.activity
        val preferencesName = "chat-opening-history-${System.nanoTime()}"
        val fixture = composeRule.runOnUiThread { HeldChatHistoryFixture(activity, preferencesName) }
        val firstMessageDraw = AtomicReference<ConversationTranscriptDraw?>()
        val rootDraws = AtomicInteger()
        val mounted = mutableStateOf(true)
        try {
            composeRule.runOnUiThread {
                ConversationTranscriptDrawProbe.observer = { draw ->
                    if (draw.visibleItemKeys.any { conversationAnchorMessageId(it) != null }) {
                        firstMessageDraw.compareAndSet(null, draw)
                    }
                }
            }
            composeRule.setContent {
                if (mounted.value) {
                    ObserveStartupRootDraws(onDrawCompleted = { rootDraws.incrementAndGet() })
                    WhiteNoiseTheme { ProvideWindowLayout { MainShell(appState = fixture.appState) } }
                }
            }
            tapFixtureChat(fixture)
            composeRule.waitUntil(OPEN_TIMEOUT_MS) { fixture.snapshotEntered.count == 0L }
            composeRule.onNodeWithTag(CONVERSATION_TOP_BAR_TAG).assertIsDisplayed()
            composeRule.onNode(hasSetTextAction()).assertIsDisplayed()
            assertPreviewIsSeeded(fixture)
            repeat(2) { awaitAnotherRootDraw(rootDraws) }
            assertNull("The chat-list preview drew while history was still held", firstMessageDraw.get())

            fixture.releaseSnapshot.countDown()
            composeRule.waitUntil(OPEN_TIMEOUT_MS) { firstMessageDraw.get() != null }
            assertOpeningHistoryDraw(checkNotNull(firstMessageDraw.get()), fixture)
        } finally {
            fixture.releaseSnapshot.countDown()
            composeRule.runOnUiThread {
                ConversationTranscriptDrawProbe.observer = null
                mounted.value = false
            }
            composeRule.waitForIdle()
            composeRule.runOnUiThread {
                fixture.appState.profileScope.cancel()
                fixture.appState.mutationsScope.cancel()
                activity.deleteSharedPreferences(preferencesName)
            }
        }
    }

    /** Opens the projected row through the Chats screen's touch handler. */
    private fun tapFixtureChat(fixture: HeldChatHistoryFixture) {
        val app = fixture.appState
        composeRule.waitUntil(OPEN_TIMEOUT_MS) {
            composeRule.runOnUiThread {
                val chats = app.chatsController
                chats?.boundAccountRef == app.activeAccountRef && chats?.isLoading == false
            }
        }
        composeRule.runOnIdle { checkNotNull(app.chatsController).applyChatListRow(fixture.chatRow) }
        val title = requireNotNull(fixture.chatRow.title)
        composeRule.waitUntil(OPEN_TIMEOUT_MS) {
            composeRule.onAllNodes(hasText(title)).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.mainClock.advanceTimeBy(CHAT_LIST_HEAD_INPUT_GATE_MILLIS + CHAT_LIST_ROW_PLACEMENT_MAX_MILLIS)
        composeRule.onNodeWithText(title).assertIsDisplayed().performTouchInput { click() }
    }

    /** Checks that the held page has left only the Chats preview in the controller. */
    private fun assertPreviewIsSeeded(fixture: HeldChatHistoryFixture) {
        composeRule.runOnIdle {
            val app = fixture.appState
            val groupId = fixture.chatRow.groupIdHex
            val conversation = checkNotNull(app.conversationControllers.newestMatching(app.activeAccountRef, groupId))
            val seed = checkNotNull(conversation.timeline.singleOrNull())
            assertEquals(fixture.latest.messageIdHex, seed.record.messageIdHex)
            assertTrue("The Chats tap must create a display-only preview for this test", seed.isInitialSeed)
        }
    }

    /** Requests and waits for a new Android root draw without advancing the native page. */
    private fun awaitAnotherRootDraw(rootDraws: AtomicInteger) {
        val previous = rootDraws.get()
        composeRule.runOnUiThread {
            composeRule.activity.window.decorView
                .postInvalidateOnAnimation()
        }
        composeRule.waitUntil(OPEN_TIMEOUT_MS) { rootDraws.get() > previous }
    }

    /** Checks that the first visible frame shows both fixture messages in reading order. */
    private fun assertOpeningHistoryDraw(
        firstDraw: ConversationTranscriptDraw,
        fixture: HeldChatHistoryFixture,
    ) {
        val messages = listOf(fixture.older, fixture.latest)
        assertEquals(messages.map { it.messageIdHex }, firstDraw.messageIds)
        assertTrue(
            "The first transcript did not place both neighboring messages in view",
            messages.all { "msg:${it.messageIdHex}" in firstDraw.visibleItemKeys },
        )
        val older = composeRule.onNodeWithText(fixture.older.plaintext, useUnmergedTree = true).assertIsDisplayed()
        val newest = composeRule.onNodeWithText(fixture.latest.plaintext, useUnmergedTree = true).assertIsDisplayed()
        assertTrue(older.fetchSemanticsNode().boundsInRoot.bottom <= newest.fetchSemanticsNode().boundsInRoot.top)
        assertEquals(0, fixture.timeline.backwardsCallCount)
    }

    private companion object {
        const val OPEN_TIMEOUT_MS = 10_000L
    }
}

/** Records completed Android root draws, including reuse of a previously painted transcript layer. */
@Composable
private fun ObserveStartupRootDraws(
    onAttached: () -> Unit = {},
    onDrawCompleted: () -> Unit = {},
) {
    val view = LocalView.current
    DisposableEffect(view) {
        val observer = view.viewTreeObserver
        val listener =
            ViewTreeObserver.OnDrawListener {
                val completed = ConversationTranscriptDrawProbe.beginRootDraw()
                view.post {
                    completed?.invoke()
                    onDrawCompleted()
                }
            }
        observer.addOnDrawListener(listener)
        onAttached()
        onDispose { if (observer.isAlive) observer.removeOnDrawListener(listener) }
    }
}

/** Exposes the latest row in Chats and holds both authoritative records behind the native snapshot seam. */
private class HeldChatHistoryFixture(
    context: Context,
    preferencesName: String,
) {
    val older = timelineRecord(ConversationTimelineTestIds.MESSAGE_A, 1uL, "Previous local message")
    val latest = timelineRecord(ConversationTimelineTestIds.MESSAGE_B, 2uL, "Latest local message")
    val snapshotEntered = CountDownLatch(1)
    val releaseSnapshot = CountDownLatch(1)
    val timeline =
        ScriptedConversationTimelineSubscription(timelinePage(older, latest)).apply {
            beforeSnapshotReply = {
                snapshotEntered.countDown()
                check(releaseSnapshot.await(15, TimeUnit.SECONDS)) { "The test did not release the history snapshot" }
            }
        }
    val chatRow =
        notificationChatListRow().let { row ->
            row.copy(
                lastMessage = checkNotNull(row.lastMessage).copy(plaintext = latest.plaintext),
                unreadCount = 0uL,
                hasUnread = false,
                firstUnreadMessageIdHex = null,
                lastReadMessageIdHex = latest.messageIdHex,
                lastReadTimelineAt = latest.timelineAt,
            )
        }
    private val subscriptions = ScriptedConversationLiveSubscriptions(listOf(timeline), conversationTimelineTestGroup())
    val appState =
        conversationTimelineTestAppState(
            subscriptions.subscriptions,
            preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE),
        ).apply { markFixtureReady() }
}

/** Binds the real controller to two bounded native snapshots and a quiet live stream. */
private class AgentStartupDrawFixture(
    context: Context,
    preferencesName: String,
) {
    private val group = conversationTimelineTestGroup()
    private val members = conversationTimelineMemberSnapshot()
    private val history = agentStartupRows(198)
    private val frame = conversationTestFrame("Opening context", MessageDraftRevisionFfi(NoPointer))
    private val wideWindow = agentStartupWindow(history, frame, hasMoreBefore = false)
    val expectedMessageIds = (11..history.size step 11).map { history[it - 1].messageIdHex }
    val first = subscription(agentStartupWindow(history.takeLast(50), frame))
    val wider = subscription(wideWindow)
    val requestedRows = CopyOnWriteArrayList<UInt>()
    private val subscriptions =
        ConversationLiveSubscriptions(
            openTimeline = { _, _, limit ->
                requestedRows += limit
                when (limit) {
                    50u -> first
                    200u -> wider
                    else -> error("unexpected opening limit $limit")
                }
            },
            openGroupState = { _, _ -> ScriptedConversationGroupStateSubscription(group) },
        )
    private val preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
    val appState =
        conversationTimelineTestAppState(subscriptions, preferences = preferences).apply { markFixtureReady() }
    private val chatRow =
        notificationChatListRow().copy(
            lastMessage = null,
            unreadCount = 0uL,
            hasUnread = false,
            firstUnreadMessageIdHex = null,
        )
    val chat = ChatListItem(group, null, null, 1, members, projection = chatRow)
    val controller =
        ConversationController(
            appState,
            group,
            initialMemberSnapshot = members,
            initialChatListRow = chatRow,
            groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
        )

    /** Installs the native anchor and read metadata alongside a scripted snapshot. */
    private fun subscription(window: InstalledConversationWindow): ScriptedConversationTimelineSubscription =
        ScriptedConversationTimelineSubscription(window.page).apply { installedWindow = window }
}

/** Enters the signed-in shell for a fixture without starting a separate app runtime. */
private fun WhiteNoiseAppState.markFixtureReady() {
    WhiteNoiseAppState::class.java
        .getDeclaredMethod("setPhase", AppPhase::class.java)
        .apply { isAccessible = true }
        .invoke(this, AppPhase.Ready)
}
