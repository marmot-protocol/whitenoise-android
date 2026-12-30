package dev.ipf.whitenoise.android.ui.navigation

import androidx.activity.ComponentActivity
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

            val key = globalSearchKey(ConversationTimelineTestIds.GROUP_ID, MESSAGE_ID)
            shell.awaitCondition { composed(hasTestTag("global.search.result.$key")) }
            composeRule.onNodeWithTag("global.search.result.$key").assertIsDisplayed()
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
        val page =
            timelineRecord(MESSAGE_ID, 1uL)
                .copy(groupIdHex = ConversationTimelineTestIds.GROUP_ID, plaintext = CONVERSATION_MESSAGE)
        val scripts = List(OPEN_SCRIPTS) { ScriptedConversationTimelineSubscription(timelinePage(page)) }
        val fixture =
            ReturnFixture(
                timelineScripts = scripts,
                searchableMessages = listOf(page),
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
        shell.withMountedShell(
            width = width,
            fixture = fixture,
            shell = { holder ->
                CompositionLocalProvider(*peopleRelationshipsFor(state)) {
                    MainShell(appState = state, stateHolder = holder)
                }
            },
        ) { _, holder ->
            before(fixture, holder)
            composeRule.runOnIdle {
                holder.restoreSection(MainSection.Settings, SettingsDetail.AiAgents)
            }
            shell.awaitCondition { composed(hasTestTag(AGENT_ROW)) }
            composeRule.onNode(hasTestTag(AGENT_ROW)).performClick()
            val chatRow = hasTestTag("agent_details.chat.${fixture.target.groupIdHex}")
            shell.awaitCondition { composed(chatRow) }
            shell.settle()
            exercise(chatRow, holder)
        }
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
        val AGENT_ROW = "ai_agents.agent.$AGENT"
        const val CONVERSATION_MESSAGE = "agent page contract only message"
        const val OPEN_SCRIPTS = 3
    }
}
