package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.sendAgentRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Activity and sender history can deliver parts of the same turn at different times. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class AgentActivityRecoveryTest : AgentStopRoutesCase() {
    /** The overlapping row orders the other session's turns but cannot end either of them itself. */
    @Test
    fun overlappingPagesKeepThePredecessorEndedAfterPruning() {
        val sessions = listOf(claude.session("other", 1), claude.session("c", 2))
        val first = claude.turn("c1", "c", 20).copy(sourceEpoch = 40uL)
        val bridge = claude.turn("x1", "other", 22).finished().copy(sourceEpoch = 40uL)
        val replacement = claude.turn("c2", "c", 24).finished().copy(sourceEpoch = 1uL)
        native.records = sessions + first + bridge + replacement
        native.failingSenders += claude.sender
        prepareConversation(sessions)
        val timeline = controller.agentTimeline
        val old = checkNotNull(timeline.itemFor(first))
        val middle = checkNotNull(timeline.itemFor(bridge))
        val last = checkNotNull(timeline.itemFor(replacement))
        val reads = timeline.sessionReads
        assertNull(runBlocking { controller.readAgentSession(claude.sender) })
        reads.learn(listOf(old, middle), orderedTurns = listOf(old, middle))
        assertFalse(old in reads.over)
        reads.learn(listOf(last), orderedTurns = listOf(middle, last))
        assertTrue(old in reads.over)

        native.remove(replacement)
        native.failingSenders -= claude.sender
        val restored = checkNotNull(runBlocking { controller.readAgentSession(claude.sender) })
        reads.finish(claude.sender, restored)
        assertTrue(old in reads.over)
        val sent = runBlocking { controller.sendAgentRequest(old, AgentRequest.Interrupt(words = "Stop"), "token") }
        assertNull(sent)
        assertStopped()
    }

    /** Only Activity supplies the deadline. A second delivery must not restart the same lookup. */
    @Test
    fun anAlreadyPassedPageDeadlineFindsWorkInAnotherSessionOnce() {
        val hidden = claude.turn("o1", "old", 2)
        val shown = claude.turn("n1", "new", 9)
        val session = claude.session("new", 8)
        native.records = listOf(claude.session("old", 1), hidden, session, shown)
        prepareConversation(listOf(session))
        val reads = controller.agentTimeline.sessionReads
        val initial = checkNotNull(runBlocking { controller.readAgentSession(claude.sender) })
        val first = refresh(initial)
        assertEquals(shown.messageIdHex, first.turns.single().rowId)
        assertNull(first.turns.single().expiresAt)

        val dates = mapOf(shown.messageIdHex to first.since)
        assertTrue(reads.learn(emptyList(), expiring = dates))
        assertFalse(reads.learn(emptyList(), expiring = dates))
        refresh(reads.latest.getValue(claude.sender))
        assertFalse(reads.learn(emptyList(), expiring = dates))
        val open = mergeAgentTurns(emptyList(), reads.latest, reads.met, unixSecondsNow(), reads.over)
        assertEquals(hidden.messageIdHex, open.single().rowId)
    }

    /** Activity dates the first sender result between the native search and publication, with no later events. */
    @Test
    fun aDeadlineDuringTheFirstReadSearchesAnotherSessionExactlyOnce() {
        val hidden = claude.turn("o1", "old", 2)
        val shown = claude.turn("n1", "new", 9)
        val session = claude.session("new", 8)
        native.records = listOf(claude.session("old", 1), hidden, session, shown)
        prepareConversation(listOf(session))
        val reads = controller.agentTimeline.sessionReads
        val agent = claude.sender
        val initial = checkNotNull(runBlocking { controller.readAgentSession(agent) })
        val held = checkNotNull(runBlocking { controller.readAgentSessionAndTurn(agent, initial, reads.begin()) })
        assertEquals(shown.messageIdHex, held.turns.single().rowId)
        val dates = mapOf(shown.messageIdHex to held.since)
        assertFalse(reads.learn(emptyList(), expiring = dates))
        assertNull(held.turns.single().expiresAt)
        assertTrue(reads.finish(agent, held))
        val dated = reads.latest.getValue(agent)
        val next = checkNotNull(runBlocking { controller.readAgentSessionAndTurn(agent, dated, reads.begin()) })
        assertFalse(reads.finish(agent, next))
        assertFalse(reads.learn(emptyList(), expiring = dates))
        val open = mergeAgentTurns(emptyList(), reads.latest, reads.met, unixSecondsNow(), reads.over)
        assertEquals(hidden.messageIdHex, open.single().rowId)
    }

    /** Dating a previously published row during a second read cannot discharge the missing search. */
    @Test
    fun anExpiryBetweenReadsStillSearchesBehindTheDisplayedTurn() {
        val hidden = claude.turn("o1", "old", 2)
        val shown = claude.turn("n1", "new", 9)
        val session = claude.session("new", 8)
        native.records = listOf(claude.session("old", 1), hidden, session, shown)
        prepareConversation(listOf(session))
        val reads = controller.agentTimeline.sessionReads
        val agent = claude.sender
        val initial = checkNotNull(runBlocking { controller.readAgentSession(agent) })
        val first = checkNotNull(runBlocking { controller.readAgentSessionAndTurn(agent, initial, reads.begin()) })
        assertFalse(reads.finish(agent, first.copy(since = first.since - 1uL)))
        val previous = reads.latest.getValue(agent)
        assertNull(previous.turns.single().expiresAt)
        val held = checkNotNull(runBlocking { controller.readAgentSessionAndTurn(agent, previous, reads.begin()) })
        assertEquals(shown.messageIdHex, held.turns.single().rowId)
        val dates = mapOf(shown.messageIdHex to held.since)
        assertFalse(reads.learn(emptyList(), expiring = dates))
        assertEquals(
            held.since,
            reads.latest
                .getValue(agent)
                .turns
                .single()
                .expiresAt,
        )
        assertNull(held.turns.single().expiresAt)
        assertTrue(reads.finish(agent, held))
        val dated = reads.latest.getValue(agent)
        val next = checkNotNull(runBlocking { controller.readAgentSessionAndTurn(agent, dated, reads.begin()) })
        assertFalse(reads.finish(agent, next))
        val open = mergeAgentTurns(emptyList(), reads.latest, reads.met, unixSecondsNow(), reads.over)
        assertEquals(hidden.messageIdHex, open.single().rowId)
    }

    /** The projection retag arrives before either copy of the changed turn has been decoded. */
    @Test
    fun aDelayedPageAfterARetagCannotDisplaceTheRunningTurn() {
        val session = claude.session("c", 1)
        val stale = claude.turn("c2", "c", 8)
        val moved = claude.turn("c2", "other", 8, version = 2)
        native.records = listOf(session, claudeTurn)
        open(loaded = listOf(session))
        await { native.openStreams == 1 && working.singleOrNull()?.rowId == claudeTurn.messageIdHex }
        settle()
        val timeline = controller.agentTimeline
        val reads = timeline.sessionReads
        val observation = reads.over.sessionObservation
        composeRule.runOnIdle {
            native.failingSenders += claude.sender
            native.put(moved)
        }
        await { reads.over.sessionObservation > observation && native.failures > 0 }
        composeRule.runOnIdle {
            val first = checkNotNull(timeline.itemFor(claudeTurn))
            val delayed = checkNotNull(timeline.itemFor(stale))
            reads.learn(listOf(delayed), orderedTurns = listOf(first, delayed))
        }
        settle()
        assertEquals(listOf(claudeTurn.messageIdHex), working.map { it.rowId })
        assertTrue(reads.met[claude.sender].orEmpty().none { it.rowId == stale.messageIdHex })

        // Rebuilding from native history can legitimately withdraw the retag.
        composeRule.runOnIdle {
            native.records = listOf(session, claudeTurn, stale)
            native.failingSenders -= claude.sender
            activity.sessions?.refresh()
        }
        await { working.singleOrNull()?.rowId == stale.messageIdHex }
        assertEquals("c", working.single().namedSession)
    }

    /** Performs one successful selector read without any stream, timer or transcript update. */
    private fun refresh(previous: AgentSelectorRead): AgentSelectorRead {
        val reads = controller.agentTimeline.sessionReads
        val next = runBlocking { controller.readAgentSessionAndTurn(claude.sender, previous, reads.begin()) }
        reads.finish(claude.sender, checkNotNull(next))
        return reads.latest.getValue(claude.sender)
    }
}
