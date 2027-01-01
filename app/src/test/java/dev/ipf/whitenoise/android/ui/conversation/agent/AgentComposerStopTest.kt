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

    /** An agent works on a turn in the open states alone. */
    @Test
    fun onlyAnOpenTurnIsRunning() {
        AgentItemState.entries.forEach { state ->
            val turns = listOf(turn("t1", CODEX, state))
            assertEquals(state.name, state.isOpen, mergeAgentTurns(turns, emptyMap()).isNotEmpty())
        }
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
        assertEquals(listOf("t1"), mergeAgentTurns(items, emptyMap()).map { it.rowId })
        assertEquals(emptyList<AgentItem>(), mergeAgentTurns(items.drop(1), emptyMap()))
    }

    /** Merging keeps the higher version of a row and ignores a stale one. */
    @Test
    fun mergeKeepsTheHigherVersionPerRow() {
        val window = listOf(turn("t1", CODEX, AgentItemState.Running))
        val newer = turn("t1", CODEX, AgentItemState.Done).copy(version = 2)
        assertEquals(emptyList<AgentItem>(), mergeAgentTurns(window, read(newer)))
        val stale = turn("t1", CODEX, AgentItemState.Done).copy(version = 0)
        assertEquals(window, mergeAgentTurns(window, read(stale)))
    }

    /** Merging adds an agent's latest turn from outside the loaded window. */
    @Test
    fun mergeAddsATurnFromOutsideTheWindow() {
        val outside = turn("t0", CODEX, AgentItemState.Running).copy(timelineAt = 1uL)
        val window = listOf(turn("t1", CLAUDE, AgentItemState.Running).copy(timelineAt = 2uL))
        assertEquals(listOf(outside) + window, mergeAgentTurns(window, read(outside)))
        assertEquals(window, mergeAgentTurns(window, emptyMap()))
    }

    /** An agent's newer read turn replaces its older closed window turn. */
    @Test
    fun anOlderClosedWindowTurnDoesNotHideTheLatestOpenOne() {
        val history = listOf(turn("old", CODEX, AgentItemState.Done).copy(timelineAt = 1uL))
        val latest = turn("new", CODEX, AgentItemState.Running).copy(timelineAt = 2uL)
        assertEquals(listOf(latest), mergeAgentTurns(history, read(latest)))
    }

    /** A turn kept from an earlier read, while the next read fails, does not hide a newer turn in the window. */
    @Test
    fun aKeptOlderReadDoesNotHideANewerWindowTurn() {
        val kept = turn("a", CODEX, AgentItemState.Done).copy(timelineAt = 1uL)
        val window = listOf(turn("b", CODEX, AgentItemState.Running).copy(timelineAt = 2uL))
        assertEquals(window, mergeAgentTurns(window, read(kept)))
        // Another agent's read turn still counts beside it.
        val other = turn("c", CLAUDE, AgentItemState.Running).copy(timelineAt = 3uL)
        assertEquals(window + other, mergeAgentTurns(window, read(kept) + read(other)))
    }

    /** A kept read turn landing at the same moment as another window turn of its agent gives way to the window. */
    @Test
    fun aKeptReadTiedWithAWindowTurnGivesWay() {
        val kept = turn("a", CODEX, AgentItemState.Running).copy(timelineAt = 5uL)
        val window = listOf(turn("b", CODEX, AgentItemState.Done).copy(timelineAt = 5uL))
        assertEquals(emptyList<AgentItem>(), mergeAgentTurns(window, read(kept)))
    }

    /**
     * A read that looked at the loaded rows has the agent's latest turn even when a window turn carries a later
     * timestamp, as after an epoch change whose clock ran behind.
     */
    @Test
    fun aReadWinsOverALaterStampedTurnItChecked() {
        val latest = turn("new", CODEX, AgentItemState.Running).copy(timelineAt = 1uL)
        val window = listOf(turn("old", CODEX, AgentItemState.Done).copy(timelineAt = 9uL))
        assertEquals(emptyList<AgentItem>(), mergeAgentTurns(window, read(latest)))
        assertEquals(listOf(latest), mergeAgentTurns(window, read(latest, checked = window)))
    }

    /** Selecting among out-of-order candidates visits a long retained chain only a bounded number of times. */
    @Test
    fun findingANativeSuccessorDoesNotWalkTheChainForEveryCandidate() {
        val chain = List(2_000) { turn("row-$it", CODEX, AgentItemState.Running) }
        val otherSessions =
            List(3) { session ->
                List(2) { row ->
                    turn("other-$session-$row", CODEX, AgentItemState.Running).copy(session = "other-$session")
                }
            }
        var visits = 0
        val edges =
            (chain.zipWithNext() + otherSessions.flatMap { it.zipWithNext() }).associate { (earlier, later) ->
                val link = setOf(earlier.rowId)
                later.rowId to
                    object : Set<String> by link {
                        override fun iterator(): Iterator<String> {
                            visits++
                            return link.iterator()
                        }
                    }
            }
        val read = chain[1_900]
        val newest = chain.last()
        val candidates = chain.subList(1_750, 1_850) + newest + read
        val order = AgentTurnOrder(edges)
        assertEquals(newest, order.newest(candidates, read))
        assertTrue("Visited $visits links for ${chain.size} known rows", visits <= edges.size * 2 + 2)

        visits = 0
        for ((previous, current) in otherSessions) {
            assertEquals(current, order.newest(listOf(current, previous), previous))
        }
        assertTrue("Visited $visits links across the three other sessions", visits <= otherSessions.size * 2)
    }

    /**
     * The activity page can hold a turn that the read did not know. An open one that began after the read turn wins.
     * One that ended, began earlier in the same session or was not running for the read does not, until it changes.
     */
    @Test
    fun aReadGivesWayToANewerOpenTurnItDidNotKnow() {
        val ended = turn("a", CODEX, AgentItemState.Done).copy(timelineAt = 5uL)
        val started = turn("b", CODEX, AgentItemState.Running).copy(timelineAt = 6uL)
        val none = emptyList<AgentItem>()

        fun stops(
            onPage: AgentItem,
            window: List<AgentItem> = listOf(ended),
            checked: List<AgentItem> = none,
        ): List<AgentItem> {
            val page = listOf(ended, onPage).sortedBy { it.timelineAt }
            return mergeAgentTurns(window, read(ended, checked = checked), met(page))
        }

        assertEquals(listOf(started), stops(started))
        assertEquals(listOf(started), stops(started, window = none))
        assertEquals(none, stops(started, checked = listOf(started)))
        assertEquals(none, stops(started, window = listOf(ended, started), checked = listOf(started)))
        val changed = started.copy(version = 2)
        assertEquals(listOf(changed), stops(changed, checked = listOf(started)))
        assertEquals(none, stops(started.copy(timelineAt = 4uL)))
        assertEquals(none, stops(started.copy(state = AgentItemState.Done)))
        val other = turn("c", CLAUDE, AgentItemState.Running).copy(timelineAt = 7uL)
        assertEquals(listOf(other), stops(other))
    }

    /**
     * While the shown session has an open turn, a later one of another session is not what Stop means, wherever it is
     * known. A later turn of the shown session is, and leaves no Stop once it ended.
     */
    @Test
    fun theShownSessionsOpenTurnGivesWayOnlyToItsOwnSuccessor() {
        val first = turn("a", CODEX, AgentItemState.Running).copy(timelineAt = 5uL)
        val elsewhere = turn("c", CODEX, AgentItemState.Running).copy(timelineAt = 9uL, session = "other")
        val next = turn("b", CODEX, AgentItemState.Running).copy(timelineAt = 7uL)
        val ended = next.copy(state = AgentItemState.Done)

        fun assertStops(
            stop: AgentItem?,
            vararg since: AgentItem,
            shown: String? = first.session,
        ) {
            val reads = read(first, shown = shown)
            val expected = listOfNotNull(stop)
            assertEquals("on the page", expected, mergeAgentTurns(listOf(first), reads, met(since.toList())))
            assertEquals("loaded", expected, mergeAgentTurns(listOf(first) + since, reads))
        }
        assertStops(first, elsewhere)
        assertStops(next, next, elsewhere)
        assertStops(null, ended)
        assertStops(elsewhere, ended, elsewhere)
        assertStops(elsewhere, elsewhere, shown = null)
    }

    /**
     * The last read is of an ended turn in another session than the shown one, or found no turn at all. Both start a
     * turn since, and Stop means the shown session's, whichever is later and wherever they are known.
     */
    @Test
    fun theShownSessionsNewTurnIsStoppedWhateverTheReadFound() {
        val ended = turn("a", CODEX, AgentItemState.Done).copy(timelineAt = 5uL, session = "other")
        val here = turn("b", CODEX, AgentItemState.Running).copy(timelineAt = 6uL, session = "shown")
        val elsewhere = turn("c", CODEX, AgentItemState.Running).copy(timelineAt = 7uL, session = "other")
        for (found in listOf(listOf(ended), emptyList())) {
            for (turns in listOf(listOf(here, elsewhere), listOf(elsewhere.copy(timelineAt = 6uL), here))) {
                val reads = read(*found.toTypedArray(), shown = "shown")
                assertEquals(listOf(here), mergeAgentTurns(found, reads, met(turns)))
                assertEquals(listOf(here), mergeAgentTurns(found + turns, reads))
            }
        }
    }

    /** A session that started and ended a turn since the last read does not hide the one another session works on. */
    @Test
    fun anEndedTurnDoesNotHideOneRunningInAnotherSession() {
        val first = turn("a", CODEX, AgentItemState.Running).copy(timelineAt = 5uL)
        val elsewhere = turn("b", CODEX, AgentItemState.Running).copy(timelineAt = 6uL, session = "other")
        val ended = turn("c", CODEX, AgentItemState.Done).copy(timelineAt = 7uL)
        val since = listOf(elsewhere, ended)
        val reads = read(first, shown = first.session)
        assertEquals(listOf(elsewhere), mergeAgentTurns(listOf(first), reads, met(since)))
        assertEquals(listOf(elsewhere), mergeAgentTurns(listOf(first) + since, reads))
    }

    /**
     * An ended turn that a read found does not hide an earlier one that another session still works on, also when that
     * read knew nothing of it. Only a read that found it not running takes its Stop.
     */
    @Test
    fun anEarlierTurnOfAnotherSessionKeepsItsStopUntilAReadRulesItOut() {
        val earlier = turn("a", CODEX, AgentItemState.Running).copy(timelineAt = 3uL, session = "other")
        val ended = turn("b", CODEX, AgentItemState.Done).copy(timelineAt = 5uL)
        val window = listOf(earlier, ended)
        for (shown in listOf(null, ended.session, "other")) {
            assertEquals(listOf(earlier), mergeAgentTurns(window, read(earlier, ended, shown = shown)))
            assertEquals(listOf(earlier), mergeAgentTurns(listOf(ended), read(earlier, ended, shown = shown)))
            assertEquals(listOf(earlier), mergeAgentTurns(window, read(ended, shown = shown)))
            val ruledOut = read(ended, shown = shown, checked = listOf(earlier))
            assertEquals(emptyList<AgentItem>(), mergeAgentTurns(window, ruledOut))
        }
    }

    /** Turns that newer messages pushed off the page are kept, unlike those that have left the chat. */
    @Test
    fun turnsPushedOffThePageAreKept() {
        val (a, b, c) = listOf("a", "b", "c").map { turn(it, CODEX, AgentItemState.Running) }
        val seen = AgentPageTurns(listOf(a, b, c))
        assertEquals(listOf(a, b, c), seen.next(listOf(c), nowGone = emptySet()).turns)
        val removed = seen.next(listOf(c), nowGone = setOf("a"))
        assertEquals(AgentPageTurns(listOf(b, c), gone = setOf("a")), removed)
        assertEquals("a removed row stays away", removed, removed.next(listOf(c), nowGone = emptySet()))
        assertEquals("unless it is back", listOf(a, b, c), removed.next(listOf(a, c), nowGone = emptySet()).turns)
        val ended = a.copy(version = 2, state = AgentItemState.Done)
        assertEquals(listOf(ended, b), AgentPageTurns(listOf(a)).next(listOf(ended, b), nowGone = emptySet()).turns)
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
            for (reads in listOf(emptyMap(), read(before), read(after))) {
                assertEquals("$window $page $reads", listOf(after), mergeAgentTurns(window, reads, met(page)))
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
        for ((one, other) in listOf(earlier to later, later to earlier)) {
            assertEquals(expected, mergeAgentTurns(listOf(one), emptyMap(), met = met(listOf(other))))
            assertEquals(expected, mergeAgentTurns(listOf(other), read(one)))
            assertEquals(expected, mergeAgentTurns(emptyList(), read(one), met = met(listOf(other))))
        }
    }

    /** Of two copies in one version the one with a deadline counts, whichever list it is in. */
    @Test
    fun aDeadlineLearnedLaterCountsInEveryList() {
        val before = turn("a", CLAUDE, AgentItemState.Running)
        val after = before.copy(expiresAt = 5uL)
        for ((one, other) in listOf(before to after, after to before)) {
            assertEquals(emptyList<AgentItem>(), mergeAgentTurns(emptyList(), read(one), met(listOf(other)), 5uL))
        }
    }

    /** Agents known from their reads alone are in the same order as the others, oldest turn first. */
    @Test
    fun theMostRecentOpenTurnAcrossAgentsComesLast() {
        val older = turn("a", CLAUDE, AgentItemState.Running)
        val newer = turn("b", CODEX, AgentItemState.Running)
        val merged = mergeAgentTurns(emptyList(), read(newer) + read(older))
        assertEquals(listOf(older, newer), merged)
    }

    /**
     * The read of one agent that found [turns], oldest first, the last of them to show. It also [checked] others and
     * found none of those running. The agent's surfaces show session [shown].
     */
    private fun read(
        vararg turns: AgentItem,
        shown: String? = null,
        checked: List<AgentItem> = emptyList(),
    ): Map<String, AgentSelectorRead> {
        val agent = turns.lastOrNull()?.agentPubkeyHex ?: CODEX
        val session = shown?.let { tool("session", agent).copy(session = it) }
        val versions = checked.associate { it.rowId to it.version }
        val read = AgentSelectorRead(session, turns.lastOrNull(), 0uL, turns = turns.toList(), checked = versions)
        return mapOf(agent to read)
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

    /** These [turns], such as those on an activity page, as the chat keeps them, by agent. */
    private fun met(turns: List<AgentItem>) = turns.groupBy { it.agentPubkeyHex.lowercase() }

    private companion object {
        const val CODEX = "c0de"
        const val CLAUDE = "c1a0"
    }
}
