package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.withRowsOf
import dev.ipf.whitenoise.android.state.AGENT_REPLY_TIMEOUT_MILLIS
import dev.ipf.whitenoise.android.state.AgentRequestAdmission
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which open turns the agent menu and Agent details offer to stop, and how an unanswered Stop retries. */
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

        fun stop() = sender.stopActions("Codex", enabled = true)
        val words = AgentRequest.Interrupt("Stop")
        stop().onSend(words)
        assertFalse(stop().canSend)
        now += AGENT_REPLY_TIMEOUT_MILLIS
        progress.expireRequests()
        assertTrue(stop().canRetry)
        assertEquals(1, tokens.size)
        stop().onSend(words)
        assertEquals(2, tokens.distinct().size)
        progress.confirm(CODEX, sequenceOf(tokens.first()))
        assertFalse(stop().canSend)
        assertFalse(stop().canRetry)
        progress.confirm(CODEX, sequenceOf(tokens.last()))
        assertEquals(AgentRequestStatus.Idle, stop().status)
        assertFalse(stop().canRetry)
    }

    /** Two working agents' Stops are separate: one that is stopping leaves the other ready, each with its own turn. */
    @Test
    fun eachWorkingAgentStopsOnlyItsOwnTurn() {
        val sent = mutableListOf<String>()

        fun sender(
            turn: String,
            agent: String,
        ) = AgentRequestSender(AgentRequestProgress { 0L }, turn, agent) { _, token, complete ->
            sent += turn
            complete(AgentRequestAdmission(token))
        }
        val codex = sender("t1", CODEX)
        val claude = sender("t2", CLAUDE)
        claude.stopActions("Claude", enabled = true).onSend(AgentRequest.Interrupt("Stop"))
        assertEquals(listOf("t2"), sent)
        assertFalse(claude.stopActions("Claude", enabled = true).canSend)
        assertTrue(codex.stopActions("Codex", enabled = true).canSend)
    }

    /** The activity page adds turns the chat has not loaded and never puts an older copy over a newer one. */
    @Test
    fun pageTurnsFillInWithoutReplacingNewerCopies() {
        val ended = turn("t1", CODEX, AgentItemState.Done).copy(version = 2, timelineAt = 5uL)
        val other = turn("t2", CLAUDE, AgentItemState.Running).copy(timelineAt = 9uL)
        val open = turn("t1", CODEX, AgentItemState.Running).copy(timelineAt = 5uL)
        val earlier = turn("t0", CODEX, AgentItemState.Running).copy(timelineAt = 1uL)
        assertEquals(listOf(earlier, ended, other), listOf(ended, other).withRowsOf(listOf(earlier, open)))
        assertEquals(listOf(other, ended), listOf(other, ended).withRowsOf(emptyList()))
    }

    /** A Stop taken from a menu that has since closed or changed page sends nothing. */
    @Test
    fun aStopFromAClosedMenuSendsNothing() {
        var accepts = true
        var sent = 0
        val stop = AgentItemActions(agentName = "Codex", enabled = true, onSend = { sent++ })
        val entry = AgentSelectorEntry(CODEX, "Codex", null, AgentStatus.Working, null, emptyList(), stop = stop)
        val shown = requireNotNull(entry.stoppingWhile { accepts }.stop)
        shown.onSend(AgentRequest.Interrupt("Stop"))
        accepts = false
        shown.onSend(AgentRequest.Interrupt("Stop"))
        assertEquals(1, sent)
    }

    /** Only the open states offer Stop, and only while the viewer may send controls. */
    @Test
    fun onlyAnOpenTurnTheViewerMayControlOffersStop() {
        AgentItemState.entries.forEach { state ->
            val turns = listOf(turn("t1", CODEX, state))
            assertEquals(state.name, state.isOpen, composerStopTurns(turns, canSendControls = true).isNotEmpty())
            assertTrue(state.name, composerStopTurns(turns, canSendControls = false).isEmpty())
        }
    }

    /** Open turns from several agents are listed most recent first. */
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

    /**
     * The activity page can hold a turn that neither the read nor the window has, although the read is as new as the
     * loaded rows. An open one that began no earlier than the read turn wins; one that ended or began earlier does not.
     */
    @Test
    fun aCurrentReadGivesWayToANewerOpenTurnOnThePageAlone() {
        val read = turn("a", CODEX, AgentItemState.Done).copy(timelineAt = 5uL)
        val started = turn("b", CODEX, AgentItemState.Running).copy(timelineAt = 6uL)
        val current = setOf(CODEX)

        fun stops(
            window: List<AgentItem>,
            onPage: AgentItem,
        ): List<AgentItem> {
            val page = listOf(read, onPage).sortedBy { it.timelineAt }
            return composerStopTurns(mergeAgentTurns(window, listOf(read), current, page), true)
        }

        assertEquals(listOf(started), stops(listOf(read), started))
        assertEquals(listOf(started), stops(emptyList(), started))
        assertEquals("the read saw this row", emptyList<AgentItem>(), stops(listOf(read, started), started))
        assertEquals(emptyList<AgentItem>(), stops(listOf(read), started.copy(timelineAt = 4uL)))
        assertEquals(emptyList<AgentItem>(), stops(listOf(read), started.copy(state = AgentItemState.Done)))
        val other = turn("c", CLAUDE, AgentItemState.Running).copy(timelineAt = 7uL)
        assertEquals(listOf(other), stops(listOf(read), other))
    }

    /**
     * While the shown session has an open turn, a later one of another session is not what Stop means, wherever it is
     * known and however new the read is. A later turn of the shown session is, and leaves no Stop once it ended.
     */
    @Test
    fun theShownSessionsOpenTurnGivesWayOnlyToItsOwnSuccessor() {
        val read = turn("a", CODEX, AgentItemState.Running).copy(timelineAt = 5uL)
        val elsewhere = turn("c", CODEX, AgentItemState.Running).copy(timelineAt = 9uL, session = "other")
        val next = turn("b", CODEX, AgentItemState.Running).copy(timelineAt = 7uL)

        fun stops(
            window: List<AgentItem>,
            page: List<AgentItem>,
            current: Set<String>,
            shown: Map<String, String> = mapOf(CODEX to checkNotNull(read.session)),
        ) = composerStopTurns(mergeAgentTurns(window, listOf(read), current, page, shown), true)
        for (current in listOf(setOf(CODEX), emptySet())) {
            assertEquals(listOf(read), stops(listOf(read), listOf(elsewhere), current))
            assertEquals(listOf(next), stops(listOf(read), listOf(next, elsewhere), current))
            val ended = next.copy(state = AgentItemState.Done)
            assertEquals(emptyList<AgentItem>(), stops(listOf(read), listOf(ended), current))
            assertEquals(listOf(elsewhere), stops(listOf(read), listOf(ended, elsewhere), current))
            assertEquals(listOf(elsewhere), stops(listOf(read), listOf(elsewhere), current, shown = emptyMap()))
        }
        assertEquals(listOf(read), stops(listOf(read, elsewhere), emptyList(), current = emptySet()))
        assertEquals(listOf(next), stops(listOf(read, next, elsewhere), emptyList(), current = emptySet()))
    }

    /**
     * The last read is of an ended turn in another session than the shown one. Both start a turn since, and Stop means
     * the shown session's, whichever is later and wherever they are known.
     */
    @Test
    fun theShownSessionsNewTurnIsStoppedAlthoughTheReadIsOfAnother() {
        val read = turn("a", CODEX, AgentItemState.Done).copy(timelineAt = 5uL, session = "other")
        val here = turn("b", CODEX, AgentItemState.Running).copy(timelineAt = 6uL, session = "shown")
        val elsewhere = turn("c", CODEX, AgentItemState.Running).copy(timelineAt = 7uL, session = "other")
        val shown = mapOf(CODEX to "shown")
        for (turns in listOf(listOf(here, elsewhere), listOf(elsewhere.copy(timelineAt = 6uL), here))) {
            for (current in listOf(setOf(CODEX), emptySet())) {
                val onPage = mergeAgentTurns(listOf(read), listOf(read), current, turns, shown)
                assertEquals(listOf(here), composerStopTurns(onPage, true))
            }
            val loaded = mergeAgentTurns(listOf(read) + turns, listOf(read), shown = shown)
            assertEquals(listOf(here), composerStopTurns(loaded, true))
        }
    }

    /** A session that started and ended a turn since the last read does not hide the one another session works on. */
    @Test
    fun anEndedTurnDoesNotHideOneRunningInAnotherSession() {
        val read = turn("a", CODEX, AgentItemState.Running).copy(timelineAt = 5uL)
        val elsewhere = turn("b", CODEX, AgentItemState.Running).copy(timelineAt = 6uL, session = "other")
        val ended = turn("c", CODEX, AgentItemState.Done).copy(timelineAt = 7uL)
        val shown = mapOf(CODEX to checkNotNull(read.session))
        val since = listOf(elsewhere, ended)
        for (current in listOf(setOf(CODEX), emptySet())) {
            val onPage = mergeAgentTurns(listOf(read), listOf(read), current, since, shown)
            assertEquals(listOf(elsewhere), composerStopTurns(onPage, true))
        }
        val loaded = mergeAgentTurns(listOf(read) + since, listOf(read), shown = shown)
        assertEquals(listOf(elsewhere), composerStopTurns(loaded, true))
    }

    /** An open turn from before the last read's stays without Stop, since its session went on without ending it. */
    @Test
    fun anOpenTurnFromBeforeTheReadIsNotStopped() {
        val left = turn("a", CODEX, AgentItemState.Running).copy(timelineAt = 3uL, session = "other")
        val read = turn("b", CODEX, AgentItemState.Done).copy(timelineAt = 5uL)
        for (shown in listOf(emptyMap(), mapOf(CODEX to "other"))) {
            val merged = mergeAgentTurns(listOf(left, read), listOf(read), shown = shown)
            assertEquals(emptyList<AgentItem>(), composerStopTurns(merged, true))
        }
    }

    /** Turns that newer messages pushed off the page are kept, unlike a deleted one or one gone from its middle. */
    @Test
    fun turnsPushedOffThePageAreKept() {
        val (a, b, c) = listOf("a", "b", "c").map { turn(it, CODEX, AgentItemState.Done) }
        val d = turn("d", CODEX, AgentItemState.Done)
        val none = emptySet<String>()
        assertEquals(listOf(a, b, c, d), listOf(c, d).withSeenTurns(listOf(a, b, c), none))
        assertEquals(listOf(b, c, d), listOf(c, d).withSeenTurns(listOf(a, b, c), setOf("a")))
        assertEquals(listOf(a, c), listOf(a, c).withSeenTurns(listOf(a, b, c), none))
        assertEquals(listOf(a, b), emptyList<AgentItem>().withSeenTurns(listOf(a, b), none))
        val ended = a.copy(version = 2)
        assertEquals(listOf(ended, b), listOf(ended, b).withSeenTurns(listOf(a), none))
    }

    /** After an epoch change whose clock ran behind, the later epoch's turn is the agent's latest, wherever it is. */
    @Test
    fun aLaterEpochBeatsALaterClock() {
        val before = turn("b", CODEX, AgentItemState.Done).copy(timelineAt = 9uL, sourceEpoch = 1uL)
        val after = turn("a", CODEX, AgentItemState.Running).copy(timelineAt = 4uL, sourceEpoch = 2uL)
        assertLatest(before, after)
        assertLatest(before.copy(state = AgentItemState.Running), after)
        assertLatest(before.copy(state = AgentItemState.Running), after.copy(state = AgentItemState.Done))
    }

    /** Turns of one epoch and moment follow their message ids, wherever each of them is known. */
    @Test
    fun turnsOfOneMomentFollowTheirMessageIds() {
        val first = turn("a", CODEX, AgentItemState.Done).copy(timelineAt = 5uL, sourceEpoch = 1uL)
        val second = turn("b", CODEX, AgentItemState.Running).copy(timelineAt = 5uL, sourceEpoch = 1uL)
        assertLatest(first, second)
        assertLatest(first.copy(state = AgentItemState.Running), second.copy(state = AgentItemState.Done))
    }

    /**
     * An upgraded chat's turns from before the upgrade come first although their epochs are higher. No row says so, but
     * the list they share with the running turn does, whether that is the loaded rows, the page or both.
     */
    @Test
    fun aTurnFromBeforeTheChatsUpgradeStaysEarlier() {
        val before = turn("b", CODEX, AgentItemState.Done).copy(timelineAt = 4uL, sourceEpoch = 40uL)
        val after = turn("a", CODEX, AgentItemState.Running).copy(timelineAt = 9uL, sourceEpoch = 1uL)
        val rows = listOf(before, after)
        val none = emptyList<AgentItem>()
        val places =
            listOf(rows to none, none to rows, rows to rows, listOf(after) to rows, rows to listOf(before))
        for ((window, page) in places) {
            for (read in listOf(none, listOf(before), listOf(after))) {
                val merged = mergeAgentTurns(window, read, page = page)
                assertEquals("$window $page $read", listOf(after), composerStopTurns(merged, true))
            }
        }
    }

    /** Rows whose epoch is not known come before those with one, and rows only this device has come after them. */
    @Test
    fun rowsWithoutAnEpochKeepMdksPlaces() {
        val unknown = turn("c", CODEX, AgentItemState.Done).copy(timelineAt = 9uL, fromGroupMessage = true)
        val known = turn("b", CODEX, AgentItemState.Done).copy(timelineAt = 5uL, sourceEpoch = 1uL)
        val local = turn("a", CODEX, AgentItemState.Running).copy(timelineAt = 1uL)
        assertEquals(listOf(unknown, known, local), listOf(local).withRowsOf(listOf(unknown, known)))
    }

    /** While reads fail, [later] is the only turn Stop can mean, with either one in the window, on the page or kept. */
    private fun assertLatest(
        earlier: AgentItem,
        later: AgentItem,
    ) {
        val expected = listOf(later).filter { it.state.isOpen }
        for ((window, page) in listOf(earlier to later, later to earlier)) {
            val merged = mergeAgentTurns(listOf(window), emptyList(), page = listOf(page))
            assertEquals(listOf(earlier, later), merged)
            assertEquals(expected, composerStopTurns(merged, true))
        }
        for ((kept, other) in listOf(earlier to later, later to earlier)) {
            val inWindow = mergeAgentTurns(listOf(other), listOf(kept))
            assertEquals(expected, composerStopTurns(inWindow, true))
            val onPage = mergeAgentTurns(emptyList(), listOf(kept), page = listOf(other))
            assertEquals(expected, composerStopTurns(onPage, true))
        }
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
