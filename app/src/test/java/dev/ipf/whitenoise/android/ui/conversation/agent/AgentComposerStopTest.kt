package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.ui.conversation.composer.VoiceComposerPhase
import dev.ipf.whitenoise.android.ui.conversation.composer.composerShowsStop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which disc the composer shows: Stop for the chat's working agent while nothing is drafted, otherwise Send. */
class AgentComposerStopTest {
    @Test
    fun noAgentKeepsSend() {
        assertFalse(showsStop(emptyList()))
    }

    @Test
    fun openTurnWithAnEmptyBoxShowsStop() {
        assertTrue(showsStop(listOf(turn("t1", CODEX, AgentItemState.Running))))
        assertTrue(showsStop(listOf(turn("t1", CODEX, AgentItemState.Waiting)), text = "  "))
    }

    @Test
    fun openTurnWithTextKeepsSend() {
        assertFalse(showsStop(listOf(turn("t1", CODEX, AgentItemState.Running)), text = "and also"))
    }

    @Test
    fun closedTurnKeepsSend() {
        AgentItemState.entries.filterNot { it.isOpen }.forEach { state ->
            assertFalse(state.name, showsStop(listOf(turn("t1", CODEX, state))))
        }
    }

    @Test
    fun viewerWhoCannotSendControlsKeepsSend() {
        assertFalse(showsStop(listOf(turn("t1", CODEX, AgentItemState.Running)), canSendControls = false))
    }

    @Test
    fun stagedWorkKeepsSend() {
        val working = listOf(turn("t1", CODEX, AgentItemState.Running))
        assertFalse(showsStop(working, attachments = true))
        assertFalse(showsStop(working, editing = "message"))
        VoiceComposerPhase.entries.filterNot { it == VoiceComposerPhase.Idle }.forEach { phase ->
            assertFalse(phase.name, showsStop(working, voice = phase))
        }
    }

    @Test
    fun severalOpenTurnsListTheMostRecentFirst() {
        val items =
            listOf(
                turn("t1", CODEX, AgentItemState.Running),
                tool("x1", CODEX),
                turn("t2", CLAUDE, AgentItemState.Running),
                tool("x2", CLAUDE),
            )
        assertEquals(listOf("t2", "t1"), composerStopTurns(items, canSendControls = true).map { it.rowId })
    }

    @Test
    fun anAgentsNewerClosedTurnSupersedesItsStaleOpenTurn() {
        val items =
            listOf(
                turn("t1", CLAUDE, AgentItemState.Running),
                turn("t2", CODEX, AgentItemState.Running),
                turn("t3", CODEX.uppercase(), AgentItemState.Done),
            )
        assertEquals(listOf("t1"), composerStopTurns(items, canSendControls = true).map { it.rowId })
        assertTrue(composerStopTurns(items.drop(1), canSendControls = true).isEmpty())
    }

    @Test
    fun openToolCallsAreNotTurns() {
        assertTrue(composerStopTurns(listOf(tool("x1", CODEX)), canSendControls = true).isEmpty())
    }

    @Suppress("LongParameterList")
    private fun showsStop(
        items: List<AgentItem>,
        canSendControls: Boolean = true,
        text: String = "",
        attachments: Boolean = false,
        editing: String? = null,
        voice: VoiceComposerPhase = VoiceComposerPhase.Idle,
    ): Boolean =
        composerStopTurns(items, canSendControls).singleOrNull() != null &&
            composerShowsStop(text, attachments, editing, voice)

    @Test
    fun mergeKeepsTheHigherVersionPerRow() {
        val window = listOf(turn("t1", CODEX, AgentItemState.Running))
        val newer = turn("t1", CODEX, AgentItemState.Done).copy(version = 2)
        assertEquals(listOf(newer), mergeAgentTurns(window, listOf(newer)))
        val stale = turn("t1", CODEX, AgentItemState.Done).copy(version = 0)
        assertEquals(window, mergeAgentTurns(window, listOf(stale)))
    }

    @Test
    fun mergePrefersEachAgentsLatestTurn() {
        val outside = turn("t0", CODEX, AgentItemState.Running)
        val window = listOf(turn("t1", CLAUDE, AgentItemState.Done))
        assertEquals(window + outside, mergeAgentTurns(window, listOf(outside)))
        assertEquals(window, mergeAgentTurns(window, emptyList()))
        assertEquals(listOf(outside), composerStopTurns(mergeAgentTurns(window, listOf(outside)), true))
    }

    @Test
    fun anOlderClosedWindowTurnDoesNotHideTheLatestOpenOne() {
        val history = listOf(turn("old", CODEX, AgentItemState.Done))
        val latest = turn("new", CODEX, AgentItemState.Running)
        assertEquals(listOf(latest), composerStopTurns(mergeAgentTurns(history, listOf(latest)), true))
    }

    @Test
    fun theMostRecentOpenTurnAcrossAgentsComesFirst() {
        val older = turn("a", CLAUDE, AgentItemState.Running)
        val newer = turn("b", CODEX, AgentItemState.Running)
        assertEquals(listOf(newer, older), composerStopTurns(mergeAgentTurns(emptyList(), listOf(older, newer)), true))
    }

    private fun turn(
        rowId: String,
        agent: String,
        state: AgentItemState,
    ) = item(rowId, agent, state, AgentItemBody.Turn(durationMs = null))

    private fun tool(
        rowId: String,
        agent: String,
    ) = item(rowId, agent, AgentItemState.Running, AgentItemBody.Reasoning)

    private fun item(
        rowId: String,
        agent: String,
        state: AgentItemState,
        body: AgentItemBody,
    ) = AgentItem(
        rowId = rowId,
        agentPubkeyHex = agent,
        version = 1,
        state = state,
        title = "",
        text = "",
        itemId = rowId,
        session = "s",
        turn = rowId,
        body = body,
    )

    private companion object {
        const val CODEX = "c0de"
        const val CLAUDE = "c1a0"
    }
}
