package dev.ipf.whitenoise.android.ui.navigation

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.knownAgentAccountsStore
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.common.peopleRelationshipsFor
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

    /** Waits until the shared chat's own message is on screen. */
    private fun awaitConversation(holder: MainShellStateHolder) {
        shell.awaitCondition { holder.selectedChat.value?.id == ConversationTimelineTestIds.GROUP_ID }
        shell.awaitCondition { composed(hasText(CONVERSATION_MESSAGE, substring = true)) }
        shell.settle()
    }

    /** Opens AI agents at [width], taps the agent there, and hands over the row of the one chat both are in. */
    private fun withAgentPage(
        width: Dp,
        exercise: (SemanticsMatcher, MainShellStateHolder) -> Unit,
    ) {
        val page =
            timelineRecord("cd".repeat(32), 1uL)
                .copy(groupIdHex = ConversationTimelineTestIds.GROUP_ID, plaintext = CONVERSATION_MESSAGE)
        val scripts = List(OPEN_SCRIPTS) { ScriptedConversationTimelineSubscription(timelinePage(page)) }
        val fixture = ReturnFixture(timelineScripts = scripts, otherTargetMembers = listOf(AGENT))
        val state = fixture.appState
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setPhase", AppPhase::class.java)
            .apply { isAccessible = true }
            .invoke(state, AppPhase.Ready)
        state.knownAgentAccountsStore.remember(ConversationTimelineTestIds.ACCOUNT_REF, AGENT)
        shell.withMountedShell(
            width = mutableStateOf(width),
            fixture = fixture,
            shell = { holder ->
                CompositionLocalProvider(*peopleRelationshipsFor(state)) {
                    MainShell(appState = state, stateHolder = holder)
                }
            },
        ) { _, holder ->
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
        val AGENT_ROW = "ai_agents.agent.$AGENT"
        const val CONVERSATION_MESSAGE = "agent page contract only message"
        const val OPEN_SCRIPTS = 3
    }
}
