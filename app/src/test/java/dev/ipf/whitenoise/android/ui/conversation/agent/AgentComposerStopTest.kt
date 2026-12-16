package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.state.AGENT_REPLY_TIMEOUT_MILLIS
import dev.ipf.whitenoise.android.state.AgentRequestAdmission
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.ui.conversation.composer.VoiceComposerPhase
import dev.ipf.whitenoise.android.ui.conversation.composer.composerShowsStop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which disc the composer shows: Stop for the chat's working agent while nothing is drafted, otherwise Send. */
class AgentComposerStopTest {
    /** Stop retries only on a fresh tap. A delayed acknowledgement belongs to the earlier tap. */
    @Test
    fun unansweredStopBecomesAvailableWithoutSendingAgain() {
        var now = 0L
        val progress = AgentRequestProgress { now }
        val tokens = mutableListOf<String>()
        val sender =
            AgentRequestSender(progress, "turn", CODEX) { _, token, complete ->
                tokens += token
                complete(AgentRequestAdmission(token))
            }

        fun stop() = sender.composerStopAction("Codex", "Stop")
        stop().onStop()
        assertTrue(stop().stopping)
        now += AGENT_REPLY_TIMEOUT_MILLIS
        progress.expireRequests()
        assertFalse(stop().stopping)
        assertTrue(stop().noResponse)
        assertEquals(1, tokens.size)
        stop().onStop()
        assertEquals(2, tokens.distinct().size)
        progress.confirm(CODEX, sequenceOf(tokens.first()))
        assertTrue(stop().stopping)
        assertFalse(stop().noResponse)
        progress.confirm(CODEX, sequenceOf(tokens.last()))
        assertFalse(stop().stopping)
    }

    /** Without a working agent the composer keeps Send. */
    @Test
    fun noAgentKeepsSend() {
        assertFalse(showsStop(emptyList()))
    }

    /** A single open turn shows Stop while the box is empty or holds only spaces. */
    @Test
    fun openTurnWithAnEmptyBoxShowsStop() {
        assertTrue(showsStop(listOf(turn("t1", CODEX, AgentItemState.Running))))
        assertTrue(showsStop(listOf(turn("t1", CODEX, AgentItemState.Waiting)), text = "  "))
    }

    /** Typed text keeps Send even while an agent works. */
    @Test
    fun openTurnWithTextKeepsSend() {
        assertFalse(showsStop(listOf(turn("t1", CODEX, AgentItemState.Running)), text = "and also"))
    }

    /** A turn in any closed state keeps Send. */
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

    /** Attachments, an edit or a voice recording in progress keep Send. */
    @Test
    fun stagedWorkKeepsSend() {
        val working = listOf(turn("t1", CODEX, AgentItemState.Running))
        assertFalse(showsStop(working, attachments = true))
        assertFalse(showsStop(working, editing = "message"))
        VoiceComposerPhase.entries.filterNot { it == VoiceComposerPhase.Idle }.forEach { phase ->
            assertFalse(phase.name, showsStop(working, voice = phase))
        }
    }

    /** Open turns from several agents are listed most recent first, so the composer shows no single Stop. */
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

    /** An agent's newer closed turn hides its older open one, matching the agent case-insensitively. */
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

    /** A running tool call is not a turn and offers no Stop. */
    @Test
    fun openToolCallsAreNotTurns() {
        assertTrue(composerStopTurns(listOf(tool("x1", CODEX)), canSendControls = true).isEmpty())
    }

    /** Whether the composer shows Stop for [items] with this draft state: exactly one open turn and nothing staged. */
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
            composerShowsStop(text.isBlank(), attachments, editing, voice)

    /** Merging keeps the higher version of a row and ignores a stale one. */
    @Test
    fun mergeKeepsTheHigherVersionPerRow() {
        val window = listOf(turn("t1", CODEX, AgentItemState.Running))
        val newer = turn("t1", CODEX, AgentItemState.Done).copy(version = 2)
        assertEquals(listOf(newer), mergeAgentTurns(window, listOf(newer)))
        val stale = turn("t1", CODEX, AgentItemState.Done).copy(version = 0)
        assertEquals(window, mergeAgentTurns(window, listOf(stale)))
    }

    /** Merging adds an agent's latest turn from outside the loaded window. */
    @Test
    fun mergePrefersEachAgentsLatestTurn() {
        val outside = turn("t0", CODEX, AgentItemState.Running)
        val window = listOf(turn("t1", CLAUDE, AgentItemState.Done))
        assertEquals(window + outside, mergeAgentTurns(window, listOf(outside)))
        assertEquals(window, mergeAgentTurns(window, emptyList()))
        assertEquals(listOf(outside), composerStopTurns(mergeAgentTurns(window, listOf(outside)), true))
    }

    /** An agent's newer read turn replaces its older closed window turn. */
    @Test
    fun anOlderClosedWindowTurnDoesNotHideTheLatestOpenOne() {
        val history = listOf(turn("old", CODEX, AgentItemState.Done).copy(timelineAt = 1uL))
        val latest = turn("new", CODEX, AgentItemState.Running).copy(timelineAt = 2uL)
        assertEquals(listOf(latest), composerStopTurns(mergeAgentTurns(history, listOf(latest)), true))
    }

    /** A turn kept from an earlier read, while the next read fails, does not hide a newer turn in the window. */
    @Test
    fun aKeptOlderReadDoesNotHideANewerWindowTurn() {
        val kept = turn("a", CODEX, AgentItemState.Done).copy(timelineAt = 1uL)
        val window = listOf(turn("b", CODEX, AgentItemState.Running).copy(timelineAt = 2uL))
        assertEquals(window, mergeAgentTurns(window, listOf(kept)))
        assertEquals(window, composerStopTurns(mergeAgentTurns(window, listOf(kept)), true))
        // Only the stale agent falls back; another agent's read turn still replaces its window turns.
        val other = turn("c", CLAUDE, AgentItemState.Running).copy(timelineAt = 3uL)
        assertEquals(window + other, mergeAgentTurns(window, listOf(kept, other)))
    }

    /** A kept read turn landing at the same moment as another window turn of its agent gives way to the window. */
    @Test
    fun aKeptReadTiedWithAWindowTurnGivesWay() {
        val kept = turn("a", CODEX, AgentItemState.Running).copy(timelineAt = 5uL)
        val window = listOf(turn("b", CODEX, AgentItemState.Done).copy(timelineAt = 5uL))
        assertEquals(window, mergeAgentTurns(window, listOf(kept)))
        assertTrue(composerStopTurns(mergeAgentTurns(window, listOf(kept)), true).isEmpty())
    }

    /**
     * A read as new as the loaded rows is the agent's latest turn even when a window turn carries a later timestamp, as
     * after an epoch change whose clock ran behind.
     */
    @Test
    fun aCurrentReadWinsOverALaterStampedWindowTurn() {
        val latest = turn("new", CODEX, AgentItemState.Running).copy(timelineAt = 1uL)
        val window = listOf(turn("old", CODEX, AgentItemState.Done).copy(timelineAt = 9uL))
        assertEquals(window, mergeAgentTurns(window, listOf(latest)))
        val current = setOf(CODEX)
        assertEquals(listOf(latest), mergeAgentTurns(window, listOf(latest), current))
        assertEquals(listOf(latest), composerStopTurns(mergeAgentTurns(window, listOf(latest), current), true))
    }

    @Test
    fun theMostRecentOpenTurnAcrossAgentsComesFirst() {
        val older = turn("a", CLAUDE, AgentItemState.Running)
        val newer = turn("b", CODEX, AgentItemState.Running)
        assertEquals(listOf(newer, older), composerStopTurns(mergeAgentTurns(emptyList(), listOf(older, newer)), true))
    }

    /** A turn row from [agent] in [state]. */
    private fun turn(
        rowId: String,
        agent: String,
        state: AgentItemState,
    ) = item(rowId, agent, state, AgentItemBody.Turn(durationMs = null))

    /** A running tool-call row from [agent]. */
    private fun tool(
        rowId: String,
        agent: String,
    ) = item(rowId, agent, AgentItemState.Running, AgentItemBody.Reasoning)

    /** An item from [agent] in [state] with [body], at version 1. */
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
