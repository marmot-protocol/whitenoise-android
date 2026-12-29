package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import dev.ipf.whitenoise.android.state.AgentDirectoryEntry
import dev.ipf.whitenoise.android.state.AgentPromptAction
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Agents reach the AI agents list after its first frame, above the rows that are already there. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h500dp-mdpi")
class AgentRowsPlacementTest {
    @get:Rule val composeRule = createComposeRule()

    private var agents by mutableStateOf(AgentRows())
    private val copies = mutableListOf<String>()

    /** The page opens at its top, so agents that arrive later are seen there. */
    @Test
    fun agentsThatArriveLaterAreShownAtTheTop() {
        showPage()
        agents = agentRows(ENTRIES) { _, index -> Text("Agent $index") }
        composeRule.onNodeWithText("Agents in your chats").assertIsDisplayed()
        composeRule.onNodeWithText("Agent 0").assertIsDisplayed()
    }

    /** Someone who already scrolled keeps the rows they were reading. */
    @Test
    fun agentsThatArriveAfterAScrollMoveNothing() {
        showPage()
        composeRule.onNodeWithTag("settings.list").performTouchInput { swipeUp() }
        composeRule.onNodeWithTag("ai_agents.docs").assertIsDisplayed()
        agents = agentRows(ENTRIES) { _, index -> Text("Agent $index") }
        composeRule.onNodeWithTag("ai_agents.docs").assertIsDisplayed()
    }

    /** Back from an agent, or after a rotation, the list returns to the agents it was scrolled to. */
    @Test
    fun aRestoredPlaceIsKeptOnceAgentsAreKnown() {
        val list = LazyListState(firstVisibleItemIndex = 6)
        composeRule.setUiOtherContent {
            AgentsFirstList(agents, list) { items(3) { Text("Setup $it") } }
        }
        composeRule.waitForIdle()
        agents = agentRows(MANY) { _, index -> Text("Agent $index\n\n\n") }
        composeRule.onNodeWithText("Agent 5\n\n\n").assertIsDisplayed()
        assertEquals(6, list.firstVisibleItemIndex)
    }

    /** A search result stays in view when agents are added above it. */
    @Test
    fun agentsThatArriveLaterLeaveASearchResultInPlace() {
        val target = settingsSearchCatalog().single { it.id == "AiAgents.docs" }
        showPage(target = target)
        composeRule.onNodeWithTag("ai_agents.docs").assertIsDisplayed()
        agents = agentRows(ENTRIES) { _, index -> Text("Agent $index") }
        composeRule.onNodeWithTag("ai_agents.docs").assertIsDisplayed()
    }

    /** The automatic copy of a new account scrolls to its confirmation below any agents. */
    @Test
    fun theAutomaticCopyShowsItsConfirmationBelowAgents() {
        agents = agentRows(MANY) { _, index -> Text("Agent $index\n\n\n") }
        var waiting: AgentPromptAction? = AgentPromptAction.Copy
        showPage(takePending = { waiting.also { waiting = null } })
        assertEquals(1, copies.size)
        composeRule.onNodeWithTag("ai_agents.feedback").assertIsDisplayed()
    }

    private fun showPage(
        target: SettingsSearchEntry? = null,
        takePending: () -> AgentPromptAction? = { null },
    ) {
        composeRule.setUiOtherContent {
            CompositionLocalProvider(LocalSettingsSearchTarget provides target) {
                AiAgentsContent(
                    npub = "npub1example",
                    onBack = {},
                    onCopy = { _, value -> copies.add(value) },
                    onOpenDocs = { true },
                    takePendingPrompt = takePending,
                    agents = agents,
                )
            }
        }
        composeRule.waitForIdle()
    }

    private companion object {
        val ENTRIES = List(2) { AgentDirectoryEntry("a$it".repeat(32), mine = false, chats = emptyList()) }
        val MANY = List(9) { AgentDirectoryEntry("a$it".repeat(32), mine = false, chats = emptyList()) }
    }
}
