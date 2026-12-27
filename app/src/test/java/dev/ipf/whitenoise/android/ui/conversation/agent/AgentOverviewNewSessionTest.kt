package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.AgentRightHolders
import dev.ipf.whitenoise.android.core.agent.AgentSessionAction
import dev.ipf.whitenoise.android.core.agent.AgentSessionRights
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    /** Settings and New session act on the current session item whatever its state; own actions still need it open. */
    @Test
    fun settingsAndNewSessionOutliveTheSessionWhileOwnActionsStayGated() {
        render()
        for (label in listOf("Model", "Compact", "New session")) node(label).assertIsEnabled()

        val done = sessionItem().copy(state = AgentItemState.Done)
        val cancelled = sessionItem().copy(state = AgentItemState.Cancelled)
        val joined = done.copy(session = null)
        for (closed in listOf(done, cancelled, joined)) {
            session = closed
            composeRule.waitForIdle()
            node("Model").assertIsEnabled()
            node("Compact").assertIsNotEnabled().performClick()
            node("New session").assertIsEnabled().performClick()
        }
        node("Model").performClick()
        node("b").performClick()
        assertEquals(
            List(3) { AgentRequest.NewSession("New session") } +
                AgentRequest.Set("model", "b", "Model · b"),
            sent,
        )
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

    /** The agent settings the chat opens offer New session for a closed session, unless the chat is read-only. */
    @Test
    fun theChatsAgentSettingsOfferItAfterTheSessionCloses() =
        assertOnlyNewSessionOffered { state, controller, readOnly ->
            AgentSettings(state, controller, readOnly)
        }

    /** The activity log's row offers New session for a closed session, unless the chat is read-only. */
    @Test
    fun theActivityLogOffersItAfterTheSessionCloses() =
        assertOnlyNewSessionOffered(expand = true) { state, controller, readOnly ->
            ActivityLogRow(state, controller, readOnly)
        }

    /**
     * A chat's first read looks only nearby, so a running session can lie behind the closed one it shows. Neither
     * surface offers New session until a read that looks everywhere has confirmed the closed one.
     */
    @Test
    fun itWaitsForTheReadThatLooksEverywhere() {
        val harness = AgentTranscriptHarness()
        val state = harness.appState("Codex")
        val controller = harness.controller(state, group = false)
        val reads = controller.agentTimeline.sessionReads
        session = sessionItem().copy(state = AgentItemState.Done)
        reads.finish(session.agentPubkeyHex, AgentSelectorRead(session, turn = null, activity = 0uL))
        var log by mutableStateOf(false)
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        if (log) ActivityLogRow(state, controller) else AgentSettings(state, controller)
                    }
                }
            }
            node("New session").assertIsNotEnabled()
            node("Model").assertIsNotEnabled()
            log = true
            composeRule.waitForIdle()
            node(composeRule.activity.getString(R.string.agent_session_controls)).performClick()
            node("New session").assertIsNotEnabled()
            node("Model").assertIsNotEnabled()

            // A failed read keeps the nearby one.
            reads.finish(session.agentPubkeyHex, null)
            composeRule.waitForIdle()
            node("New session").assertIsNotEnabled()
            node("Model").assertIsNotEnabled()

            val full = AgentSelectorRead(session, turn = null, activity = 0uL, serial = reads.begin())
            reads.finish(session.agentPubkeyHex, full)
            composeRule.waitForIdle()
            node("New session").assertIsEnabled()
            node("Model").assertIsEnabled()
            log = false
            composeRule.waitForIdle()
            node("New session").assertIsEnabled()
            node("Model").assertIsEnabled()
        } finally {
            controller.onCleared()
        }
    }

    /** The agent settings the chat opens, showing [session]. */
    @Composable
    private fun AgentSettings(
        state: WhiteNoiseAppState,
        controller: ConversationController,
        readOnly: Boolean = false,
    ) = AgentOverviews(
        overviews = listOf(AgentOverview(session, session.body as AgentItemBody.Session, AgentStatus.Idle)),
        appState = state,
        controller = controller,
        readOnly = readOnly,
        onOpenActivity = {},
    )

    /**
     * Keeping one composition alive across an open -> ended -> open state change updates the remembered sender so
     * ended sessions never trigger stale model-change holds and reopened sessions track the model label.
     */
    @Test
    fun rememberAgentRequestSenderTracksStateTransitionsAcrossOneComposition() {
        val harness = AgentTranscriptHarness()
        val state = harness.appState("Codex")
        val controller = harness.controller(state, group = false)
        val progress = AgentRequestProgress { 0L }
        val labeledModel =
            AgentSessionSetting(
                id = "model",
                label = "Model",
                value = "a",
                options = listOf("a", "b"),
                optionLabels = mapOf("a" to "Model A", "b" to "Model B"),
            )
        var currentItem by mutableStateOf(
            sessionItem().copy(
                body = AgentItemBody.Session(settings = listOf(labeledModel)),
            ),
        )
        var sender: AgentRequestSender? = null
        try {
            composeRule.setContent {
                sender = rememberAgentRequestSender(currentItem, controller, state, progress)
            }
            composeRule.waitForIdle()

            // Transition open -> ended in place while keeping the same rowId and session name.
            currentItem = currentItem.copy(state = AgentItemState.Done)
            composeRule.waitForIdle()
            requireNotNull(sender).send(AgentRequest.Set("model", "b", "Model · Model B"))
            assertNull(progress.modelChange(currentItem.agentPubkeyHex))

            // Transition ended -> open in place on a fresh row so the sender is idle again.
            currentItem = currentItem.copy(rowId = "row-session-2", state = AgentItemState.Running)
            composeRule.waitForIdle()
            requireNotNull(sender).send(AgentRequest.Set("model", "b", "Model · Model B"))
            val tracked = requireNotNull(progress.modelChange(currentItem.agentPubkeyHex))
            assertEquals("b", tracked.value)
            assertEquals("Model B", tracked.displayValue)
        } finally {
            controller.onCleared()
        }
    }

    /** The activity log's row for [session]. */
    @Composable
    private fun ActivityLogRow(
        state: WhiteNoiseAppState,
        controller: ConversationController,
        readOnly: Boolean = false,
    ) = AgentItemTimelineRow(
        agentItem = session,
        controller = controller,
        appState = state,
        context = AgentItemRowContext(showSenderName = false, readOnly = readOnly, sessionControls = true),
    )

    /** Shows a closed session in [content], opening its controls first with [expand], and checks what it offers. */
    private fun assertOnlyNewSessionOffered(
        expand: Boolean = false,
        content: @Composable (WhiteNoiseAppState, ConversationController, Boolean) -> Unit,
    ) {
        val harness = AgentTranscriptHarness()
        val state = harness.appState("Codex")
        val controller = harness.controller(state, group = false)
        var readOnly by mutableStateOf(false)
        session = sessionItem().copy(state = AgentItemState.Done)
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) { content(state, controller, readOnly) }
                }
            }
            if (expand) node(composeRule.activity.getString(R.string.agent_session_controls)).performClick()
            node("New session").assertIsEnabled()
            node("Model").assertIsEnabled()
            node("Compact").assertIsNotEnabled()

            readOnly = true
            composeRule.waitForIdle()
            node("New session").assertIsNotEnabled()
            node("Model").assertIsNotEnabled()
        } finally {
            controller.onCleared()
        }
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
