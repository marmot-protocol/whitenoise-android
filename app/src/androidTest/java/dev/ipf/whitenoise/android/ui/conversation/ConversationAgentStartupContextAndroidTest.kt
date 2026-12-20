package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.InstalledConversationWindow
import dev.ipf.whitenoise.android.state.ScriptedConversationGroupStateSubscription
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
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/** Observes the first real Android draw of a cold-opened agent conversation. */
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
                val view = LocalView.current
                DisposableEffect(view) {
                    val observer = view.viewTreeObserver
                    val listener =
                        ViewTreeObserver.OnDrawListener {
                            val completed = ConversationTranscriptDrawProbe.beginRootDraw()
                            view.post { completed?.invoke() }
                        }
                    observer.addOnDrawListener(listener)
                    fixture.controller.start()
                    onDispose { if (observer.isAlive) observer.removeOnDrawListener(listener) }
                }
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
        conversationTimelineTestAppState(subscriptions, preferences = preferences).also {
            WhiteNoiseAppState::class.java
                .getDeclaredMethod("setPhase", AppPhase::class.java)
                .apply { isAccessible = true }
                .invoke(it, AppPhase.Ready)
        }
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
