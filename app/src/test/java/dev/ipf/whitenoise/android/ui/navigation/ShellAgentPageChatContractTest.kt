package dev.ipf.whitenoise.android.ui.navigation

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.HeaderShortcut
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.knownAgentAccountsStore
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.state.updateHeaderShortcutsForDevice
import dev.ipf.whitenoise.android.ui.chats.globalSearchKey
import dev.ipf.whitenoise.android.ui.common.peopleRelationshipsFor
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_HEADER_SEARCH_TAG
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A chat opened from an agent's page in Settings goes back to that page, and from there to the list of agents. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w1280dp-h800dp-mdpi")
class ShellAgentPageChatContractTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Asserts every route audit this test drove found a well-formed stack and a matching saved section. */
    @get:Rule
    val routeAudit = ShellRouteAuditRule()
    private val shell = MountedContractShell(composeRule)
    private val width = mutableStateOf(COMPACT_WIDTH)

    /** On a phone each Back takes one step: the chat, the agent's page, the list. */
    @Test
    fun onAPhoneBackReturnsToTheAgentAndThenToTheList() {
        withAgentPage(COMPACT_WIDTH) { chatRow, holder ->
            composeRule.onNode(chatRow).performClick()
            awaitConversation(holder)

            Espresso.pressBack()
            shell.awaitCondition { holder.selectedChat.value == null && composed(chatRow) }
            shell.settle()
            assertFalse(composed(hasText(CONVERSATION_MESSAGE, substring = true)))

            Espresso.pressBack()
            shell.awaitCondition { composed(hasTestTag(AGENT_ROW)) }
            shell.settle()
            assertFalse(composed(chatRow))
        }
    }

    /** At two-pane width the agent's page stays beside the chat it opened. */
    @Test
    fun besideTheConversationTheListPaneKeepsTheAgent() {
        withAgentPage(EXPANDED_WIDTH) { chatRow, holder ->
            composeRule.onNode(chatRow).performClick()
            awaitConversation(holder)
            assertTrue(composed(chatRow and hasAnyAncestor(hasTestTag(TWO_PANE_LIST_TAG))))
        }
    }

    /** The same steps lead back when the agent's page filled a wide window and the chat then took its place. */
    @Test
    fun aChatThatFillsAWideWindowReturnsToTheAgent() {
        withAgentPage(EXPANDED_WIDTH) { chatRow, holder ->
            composeRule.runOnIdle { holder.paneStops.chosen = ChatPaneStop.ListOnly }
            shell.settle()
            composeRule.onNode(chatRow).performClick()
            awaitConversation(holder)
            composeRule.runOnIdle { assertEquals(ChatPaneStop.ConversationOnly, holder.paneStops.chosen) }

            Espresso.pressBack()
            shell.awaitCondition { holder.selectedChat.value == null }
            shell.settle()
            assertTrue("Back returns to the agent's page", composed(chatRow))

            Espresso.pressBack()
            shell.awaitCondition { composed(hasTestTag(AGENT_ROW)) }
            shell.settle()
            assertFalse(composed(chatRow))
        }
    }

    /** Beside its chat the agent's page is still what the reader left, so Back closes the chat first. */
    @Test
    fun besideTheAgentsPageBackClosesTheChatFirst() {
        withAgentPage(EXPANDED_WIDTH) { chatRow, holder ->
            composeRule.onNode(chatRow).performClick()
            awaitConversation(holder)
            backClosesTheChatAndThenTheAgentsPage(chatRow, holder)
        }
    }

    /** The order of Back survives a restart of the process, also for a chat that was open before the page. */
    @Test
    fun aRestartKeepsTheOrderOfBack() {
        val fixture = agentFixture(EXPANDED_WIDTH)
        shell.withRestartableShell(width, fixture, shell = { AgentShell(fixture, it) }) { _, holder, restart ->
            shell.openTarget(fixture, holder)
            val chatRow = openAgentPage(fixture, holder)
            composeRule.onNode(chatRow).performClick()
            awaitConversation(holder)

            val restarted = restart()
            awaitConversation(restarted)
            shell.awaitCondition { composed(chatRow) }
            backClosesTheChatAndThenTheAgentsPage(chatRow, restarted)
        }
    }

    /** The same holds when the agent's page came beside the chat later, as after unfolding the device. */
    @Test
    fun aWindowThatGrowsKeepsTheOrderOfBack() {
        withAgentPage(COMPACT_WIDTH) { chatRow, holder ->
            composeRule.onNode(chatRow).performClick()
            awaitConversation(holder)
            composeRule.runOnIdle { width.value = EXPANDED_WIDTH }
            shell.awaitCondition { composed(chatRow) }
            shell.settle()
            backClosesTheChatAndThenTheAgentsPage(chatRow, holder)
        }
    }

    /** A chat that was open before Settings is no step after the agent's page, so Back moves through Settings. */
    @Test
    fun aChatOpenedFromTheChatListStaysOpenOnBack() {
        val openChat = { fixture: ReturnFixture, holder: MainShellStateHolder -> shell.openTarget(fixture, holder) }
        withAgentPage(EXPANDED_WIDTH, before = openChat) { chatRow, holder ->
            backLeavesTheAgentsPageAndKeepsTheChat(chatRow, holder)
        }
    }

    /** Nor is a chat that a notification opened before Settings. */
    @Test
    fun aChatOpenedFromANotificationStaysOpenOnBack() {
        val openChat = { fixture: ReturnFixture, holder: MainShellStateHolder ->
            shell.openTarget(fixture, holder)
            composeRule.runOnIdle {
                val open = nextNotificationConversationOpenContext(holder.selectedChatOpenContext.value)
                val route = holder.conversationRoute(checkNotNull(holder.selectedChat.value), open)
                holder.dispatchShellNav(ShellNavEvent.CommitNotificationRoute(route))
            }
            shell.settle()
        }
        withAgentPage(EXPANDED_WIDTH, before = openChat) { chatRow, holder ->
            backLeavesTheAgentsPageAndKeepsTheChat(chatRow, holder)
        }
    }

    /** A chat opened from one agent's page is no step after another agent's page. */
    @Test
    fun aChatOfAnotherAgentStaysOpenOnBack() {
        withAgentPage(EXPANDED_WIDTH) { chatRow, holder ->
            composeRule.onNode(chatRow).performClick()
            awaitConversation(holder)
            composeRule.runOnIdle {
                val pages = listOf(null to null, SettingsDetail.AiAgents to null, SettingsDetail.AgentDetails to OTHER)
                val next = pages.map { (detail, arg) -> ShellRoute.Settings(detail, arg) }
                holder.dispatchShellNav(settingsStackChange(next))
            }
            shell.awaitCondition { composed(chatRow) }
            shell.settle()
            backLeavesTheAgentsPageAndKeepsTheChat(chatRow, holder)
        }
    }

    /** Such a chat also goes back to the chat list when it fills a wide window, not to the agent's page. */
    @Test
    fun aChatOfTheChatListThatFillsAWideWindowReturnsToThatList() {
        val openChat = { fixture: ReturnFixture, holder: MainShellStateHolder -> shell.openTarget(fixture, holder) }
        withAgentPage(EXPANDED_WIDTH, before = openChat) { chatRow, holder ->
            composeRule.runOnIdle { holder.paneStops.chosen = ChatPaneStop.ConversationOnly }
            shell.settle()

            Espresso.pressBack()
            shell.awaitCondition { holder.selectedChat.value == null }
            shell.settle()
            assertFalse("the agent's page did not open the chat", composed(chatRow))
            assertTrue(composed(hasTestTag("chats.list")))
        }
    }

    /** Opened from another page of Settings, a chat is no step after the agent's page that opened it before. */
    @Test
    fun aChatOpenedFromAnotherPageForgetsTheAgent() {
        withAgentPage(EXPANDED_WIDTH) { chatRow, holder ->
            composeRule.onNode(chatRow).performClick()
            awaitConversation(holder)
            composeRule.runOnIdle {
                holder.dispatchShellNav(settingsStackChange(listOf(ShellRoute.Settings(null, null))))
                val chat = checkNotNull(holder.selectedChat.value)
                holder.dispatchShellNav(holder.settingsConversationEvent(chat))
            }
            awaitConversation(holder)
            shell.awaitCondition { !composed(chatRow) }
            openAgentPage(chatRow, holder)
            backLeavesTheAgentsPageAndKeepsTheChat(chatRow, holder)
        }
    }

    /** On a phone, a search in such a chat that goes on in all chats shows its results. */
    @Test
    fun onAPhoneASearchInOtherChatsShowsItsResults() = searchesOtherChats(COMPACT_WIDTH)

    /** So it does where Settings stood beside the chat. */
    @Test
    fun besideSettingsASearchInOtherChatsShowsItsResults() = searchesOtherChats(EXPANDED_WIDTH)

    /** Searches in a chat opened from the agent's page at [startWidth], and then in all chats. */
    private fun searchesOtherChats(startWidth: Dp) {
        withAgentPage(startWidth) { chatRow, holder ->
            composeRule.onNode(chatRow).performClick()
            awaitConversation(holder)
            composeRule.onNodeWithTag(CONVERSATION_HEADER_SEARCH_TAG).performClick()
            composeRule.onNodeWithTag("conversation.searchField").performTextInput(CONVERSATION_MESSAGE)
            shell.settle()
            composeRule.onNodeWithTag("search-other-chats").performClick()

            val chats = listOf(ConversationTimelineTestIds.GROUP_ID to MESSAGE_ID, OTHER_CHAT to OTHER_MESSAGE_ID)
            for (key in chats.map { (chat, message) -> globalSearchKey(chat, message) }) {
                shell.awaitCondition { composed(hasTestTag("global.search.result.$key")) }
                composeRule.onNodeWithTag("global.search.result.$key").assertIsDisplayed()
            }
            assertFalse(composed(chatRow))
        }
    }

    /** Goes back once, from the agent's page to the list, with the chat still open beside it. */
    private fun backLeavesTheAgentsPageAndKeepsTheChat(
        chatRow: SemanticsMatcher,
        holder: MainShellStateHolder,
    ) {
        Espresso.pressBack()
        shell.awaitCondition { composed(hasTestTag(AGENT_ROW)) }
        shell.settle()
        assertFalse(composed(chatRow))
        assertEquals(ConversationTimelineTestIds.GROUP_ID, holder.selectedChat.value?.id)
    }

    /** Goes back twice, from the chat beside the agent's page to that page alone and then to the list. */
    private fun backClosesTheChatAndThenTheAgentsPage(
        chatRow: SemanticsMatcher,
        holder: MainShellStateHolder,
    ) {
        Espresso.pressBack()
        shell.awaitCondition { holder.selectedChat.value == null }
        shell.settle()
        assertTrue("the first Back keeps the agent's page", composed(chatRow))

        Espresso.pressBack()
        shell.awaitCondition { composed(hasTestTag(AGENT_ROW)) }
        shell.settle()
        assertFalse(composed(chatRow))
    }

    /** Waits until the shared chat's own message is on screen. */
    private fun awaitConversation(holder: MainShellStateHolder) {
        shell.awaitCondition { holder.selectedChat.value?.id == ConversationTimelineTestIds.GROUP_ID }
        shell.awaitCondition { composed(hasText(CONVERSATION_MESSAGE, substring = true)) }
        shell.settle()
    }

    /**
     * Opens AI agents at [startWidth] after [before] and taps the agent there. [exercise] gets the row of the one chat
     * both are in.
     */
    private fun withAgentPage(
        startWidth: Dp,
        before: (ReturnFixture, MainShellStateHolder) -> Unit = { _, _ -> },
        exercise: (SemanticsMatcher, MainShellStateHolder) -> Unit,
    ) {
        val fixture = agentFixture(startWidth)
        shell.withMountedShell(width, fixture, shell = { AgentShell(fixture, it) }) { _, holder ->
            before(fixture, holder)
            exercise(openAgentPage(fixture, holder), holder)
        }
    }

    /** Opens AI agents, taps the agent there and returns the row of the one chat both are in. */
    private fun openAgentPage(
        fixture: ReturnFixture,
        holder: MainShellStateHolder,
    ): SemanticsMatcher {
        val chatRow = hasTestTag("agent_details.chat.${fixture.target.groupIdHex}")
        openAgentPage(chatRow, holder)
        return chatRow
    }

    /** Opens AI agents and taps the agent there, whose page shows [chatRow]. */
    private fun openAgentPage(
        chatRow: SemanticsMatcher,
        holder: MainShellStateHolder,
    ) {
        composeRule.runOnIdle { holder.restoreSection(MainSection.Settings, SettingsDetail.AiAgents) }
        shell.awaitCondition { composed(hasTestTag(AGENT_ROW)) }
        composeRule.onNode(hasTestTag(AGENT_ROW)).performClick()
        shell.awaitCondition { composed(chatRow) }
        shell.settle()
    }

    /** The shell with the known agents of [fixture]'s account. */
    @Composable
    private fun AgentShell(
        fixture: ReturnFixture,
        holder: MainShellStateHolder,
    ) = CompositionLocalProvider(*peopleRelationshipsFor(fixture.appState)) {
        MainShell(appState = fixture.appState, stateHolder = holder)
    }

    /** An account in a window of [startWidth] with both agents in one chat, and one text in that and another chat. */
    private fun agentFixture(startWidth: Dp): ReturnFixture {
        val page =
            timelineRecord(MESSAGE_ID, 1uL)
                .copy(groupIdHex = ConversationTimelineTestIds.GROUP_ID, plaintext = CONVERSATION_MESSAGE)
        val scripts = List(OPEN_SCRIPTS) { ScriptedConversationTimelineSubscription(timelinePage(page)) }
        val fixture =
            ReturnFixture(
                timelineScripts = scripts,
                searchableMessages =
                    listOf(page, page.copy(messageIdHex = OTHER_MESSAGE_ID, groupIdHex = OTHER_CHAT)),
                otherTargetMembers = listOf(AGENT, OTHER),
            )
        val state = fixture.appState
        state.updateHeaderShortcutsForDevice(listOf(HeaderShortcut.Search))
        width.value = startWidth
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setPhase", AppPhase::class.java)
            .apply { isAccessible = true }
            .invoke(state, AppPhase.Ready)
        state.knownAgentAccountsStore.rememberAll(ConversationTimelineTestIds.ACCOUNT_REF, setOf(AGENT, OTHER))
        return fixture
    }

    /** True while any node satisfies [matcher]. */
    private fun composed(matcher: SemanticsMatcher): Boolean {
        val nodes = composeRule.onAllNodes(matcher, useUnmergedTree = true)
        return nodes.fetchSemanticsNodes().isNotEmpty()
    }

    private companion object {
        val COMPACT_WIDTH = 660.dp
        val EXPANDED_WIDTH = 661.dp
        val AGENT = "b1".repeat(32)
        val OTHER = "b2".repeat(32)
        val MESSAGE_ID = "cd".repeat(32)
        val OTHER_MESSAGE_ID = "ce".repeat(32)

        /** The first chat of the fixture's list. */
        val OTHER_CHAT = "0a".repeat(16)
        val AGENT_ROW = "ai_agents.agent.$AGENT"
        const val CONVERSATION_MESSAGE = "agent page contract only message"
        const val OPEN_SCRIPTS = 3
    }
}
