package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Every Stop of the Agent details that still load stays where it is, or leaves nothing in its place. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h480dp-mdpi")
class AgentLoadingStopTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val agents = List(AGENTS) { AgentHistoryRows("%02x".format(it + 0x51).repeat(32)) }
    private val turns = agents.mapIndexed { index, agent -> agent.turn("t$index", "s$index", index + 1) }
    private val harness = AgentTranscriptHarness()
    private lateinit var state: WhiteNoiseAppState
    private lateinit var controller: ConversationController
    private var load by mutableStateOf(AgentOverviewLoad(null, disconnected = false) {})

    /** Closes the chat. */
    @After
    fun close() {
        controller.onCleared()
    }

    /** A list that already fills its height keeps every row in place when another agent starts working. */
    @Test
    fun aNewWorkerMovesNoStopOfAFullList() = assertANewWorkerMovesNothing(fontScale = 1f, rtl = false)

    /** The same with double font size, right to left. */
    @Test
    fun aNewWorkerMovesNoStopOfAFullListLargeRtl() = assertANewWorkerMovesNothing(fontScale = 2f, rtl = true)

    private fun assertANewWorkerMovesNothing(
        fontScale: Float,
        rtl: Boolean,
    ) {
        open(turns.dropLast(1), fontScale, rtl)
        val list = composeRule.onNodeWithTag(AGENT_OVERVIEWS_LOADING_TAG).fetchSemanticsNode()
        val before = stops()
        assertTrue("the list must be full: ${before.size} of ${agents.size - 1}", before.size < agents.size - 1)

        show(turns)
        composeRule.waitForIdle()
        assertEquals(before, stops())
        val loading = composeRule.onNodeWithTag(AGENT_OVERVIEWS_LOADING_TAG)
        assertEquals(list.boundsInWindow, loading.fetchSemanticsNode().boundsInWindow)
        // The new agent is above the others, within reach.
        loading.performScrollToNode(hasContentDescription(stopText(agents.last())))
        composeRule.onNodeWithContentDescription(stopText(agents.last())).assertExists()
    }

    /** An agent blocked while the list is open is gone at once, and no other Stop takes its place. */
    @Test
    fun aBlockedAgentLeavesAnEmptyPlace() {
        open(turns.take(FEW))
        val before = stops()
        assertEquals(FEW, before.size)
        // Its turn is over, so only the kept row still names it.
        show(turns.take(FEW).mapIndexed { index, turn -> if (index == 1) turn.finished() else turn })
        composeRule.waitForIdle()
        composeRule.onNodeWithText(name(agents[1])).assertExists()

        composeRule.runOnIdle { block(BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(agents[1].sender, false, 1L)))) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(name(agents[1])).assertDoesNotExist()
        assertEquals(before - agents[1].sender, stops())
    }

    /** The same for an agent that leaves the chat in the middle of its turn. */
    @Test
    fun aDepartedAgentLeavesAnEmptyPlace() {
        open(turns.take(FEW))
        val before = stops()
        composeRule.onNodeWithText(name(agents[1])).assertExists()
        composeRule.runOnIdle {
            controller.members = controller.members.filterNot { it.memberIdHex == agents[1].sender }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(name(agents[1])).assertDoesNotExist()
        assertEquals(before - agents[1].sender, stops())
    }

    /** While the block list is unknown no agent is shown, and once it is known each has its place back. */
    @Test
    fun anUnknownBlockListHidesEveryAgent() {
        open(turns.take(FEW))
        val before = stops()
        composeRule.runOnIdle { state.runtimeMirrors.blocks.stop() }
        composeRule.waitForIdle()
        assertEquals(emptyMap<String, Rect>(), stops())
        agents.take(FEW).forEach { composeRule.onNodeWithText(name(it)).assertDoesNotExist() }

        composeRule.runOnIdle { block(BlockListSnapshotFfi(2uL, emptyList())) }
        composeRule.waitForIdle()
        assertEquals(before, stops())
    }

    /** A read that fails puts Retry where the spinner was and moves no Stop above it. */
    @Test
    fun aFailedReadMovesNoStop() {
        open(turns.take(FEW))
        val before = stops()
        composeRule.onNodeWithText("Retry").assertDoesNotExist()
        load = load.copy(disconnected = true)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Retry").assertExists()
        assertEquals(before, stops())
    }

    private fun name(agent: AgentHistoryRows): String {
        val account = controller.conversationAccountRef
        return state.displayNameForAccount(account, agent.sender)
    }

    private fun stopText(agent: AgentHistoryRows) = "Stop ${name(agent)}"

    /** Where each agent's Stop is in the window, for those that have one on the screen. */
    private fun stops(): Map<String, Rect> =
        agents
            .mapNotNull { agent ->
                val nodes = composeRule.onAllNodesWithContentDescription(stopText(agent)).fetchSemanticsNodes()
                nodes.singleOrNull()?.let { agent.sender to it.boundsInWindow }
            }.filter { (_, place) -> !place.isEmpty }
            .toMap()

    private fun block(list: BlockListSnapshotFfi) {
        val account = checkNotNull(state.activeAccountRef)
        state.runtimeMirrors.blocks.install(list, accountRef = account)
    }

    /** Makes [rows] the chat's loaded messages. */
    private fun show(rows: List<TimelineMessageRecordFfi>) {
        controller.timeline =
            rows.map {
                TimelineMessage(it.messageIdHex, TimelineProjector.toAppMessageRecord(it), MessageStatus.Received, it)
            }
    }

    /** The loading details at the bottom of a short window, as the sheet holds them, over a chat with [rows]. */
    private fun open(
        rows: List<TimelineMessageRecordFfi>,
        fontScale: Float = 1f,
        rtl: Boolean = false,
    ) {
        val names = agents.withIndex().associate { (index, agent) -> agent.sender to "Agent $index" }
        state = harness.appState("Claude", FakeAgentTimeline().apply { failing = true }.marmot(), moreNames = names)
        controller = harness.controller(state, group = true, moreAgents = agents.map { it.sender })
        show(rows)
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true, fontScale = fontScale, rtl = rtl) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    AgentOverviewsLoading(load, state, controller, readOnly = false, onOpenActivity = {})
                }
            }
        }
        composeRule.waitForIdle()
    }

    private companion object {
        const val AGENTS = 9
        const val FEW = 3
    }
}
