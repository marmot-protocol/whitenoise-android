package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.AgentRightHolders
import dev.ipf.whitenoise.android.core.agent.AgentSessionAction
import dev.ipf.whitenoise.android.core.agent.AgentSessionRights
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The agent overview keeps New session available after the session closed, and before any session started. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentOverviewNewSessionTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var session by mutableStateOf(sessionItem())
    private var actions by mutableStateOf(AgentItemActions("Codex", enabled = true))
    private val sent = mutableListOf<AgentRequest>()

    /** Settings and the agent's own actions need an open session that has a name; New session does not. */
    @Test
    fun onlyNewSessionOutlivesTheSession() {
        render()
        for (label in listOf("Model", "Compact", "New session")) node(label).assertIsEnabled()

        val done = sessionItem().copy(state = AgentItemState.Done)
        val cancelled = sessionItem().copy(state = AgentItemState.Cancelled)
        for (closed in listOf(done, cancelled, done.copy(session = null))) {
            session = closed
            composeRule.waitForIdle()
            node("Model").assertIsNotEnabled()
            node("Compact").assertIsNotEnabled().performClick()
            node("New session").assertIsEnabled().performClick()
        }
        assertEquals(List(3) { AgentRequest.NewSession("New session") }, sent)
    }

    /** A read-only chat, a request in flight and a missing right to prompt still disable it. */
    @Test
    fun theOtherGatesStillApply() {
        session = sessionItem().copy(state = AgentItemState.Done)
        render()
        node("New session").assertIsEnabled()

        actions = actions.copy(enabled = false)
        composeRule.waitForIdle()
        node("New session").assertIsNotEnabled().performClick()

        actions = AgentItemActions("Codex", enabled = true, status = AgentRequestStatus.AwaitingAgent)
        composeRule.waitForIdle()
        node("New session").assertIsNotEnabled().performClick()

        actions = AgentItemActions("Codex", enabled = true)
        val others = AgentRightHolders.Members(listOf(OTHER))
        session = sessionItem(AgentSessionRights(others, others)).copy(state = AgentItemState.Done)
        composeRule.waitForIdle()
        node("New session").assertIsNotEnabled().performClick()
        assertEquals(emptyList<AgentRequest>(), sent)
    }

    /** Finds a control by its label and scrolls it into view, so a tap reaches it. */
    private fun node(text: String): SemanticsNodeInteraction = composeRule.onNodeWithText(text).performScrollTo()

    /** Shows the overview for [session] and [actions] and records what it sends in [sent]. */
    private fun render() {
        composeRule.setContent {
            WhiteNoiseTheme {
                AgentOverviewLayout(onOpenActivity = {}) {
                    AgentOverviewSection(
                        overview = AgentOverview(session, session.body as AgentItemBody.Session, AgentStatus.Idle),
                        people = AgentOverviewPeople(VIEWER, "Codex", null) { it },
                        actions = actions.copy(onSend = { sent += it }),
                    )
                }
            }
        }
    }

    /** A running session with one setting and one action of the agent's own; tests copy it to close it. */
    private fun sessionItem(rights: AgentSessionRights? = null): AgentItem {
        val model = AgentSessionSetting("model", "Model", "a", options = listOf("a", "b"), approve = false)
        return AgentItem(
            rowId = "row-session-1",
            agentPubkeyHex = "bb".repeat(32),
            version = 1L,
            state = AgentItemState.Running,
            title = "Session",
            text = "",
            itemId = "session:1",
            session = "sess-1",
            turn = null,
            body =
                AgentItemBody.Session(
                    settings = listOf(model),
                    actions = listOf(AgentSessionAction("compact", "Compact", null)),
                    rights = rights,
                ),
        )
    }

    private companion object {
        val VIEWER = "11".repeat(32)
        val OTHER = "22".repeat(32)
    }
}
