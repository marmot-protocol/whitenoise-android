package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.sendAgentRequest
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A single selector trigger must recover from a failed restoration without hiding work from other sessions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentRestorationRetryTest : AgentStopRoutesCase() {
    /** The retry learns that the previous turn ended before its successor leaves storage. */
    @Test
    fun aFailedRestorationKeepsCurrentWorkAndRetriesBeforePruning() {
        val session = claude.session("c", 1)
        val earlier = claude.turn("n9", "c", 20).copy(sourceEpoch = 40uL)
        val successor = claude.turn("n1", "c", 25).copy(sourceEpoch = 1uL).finished()
        val current = claude.turn("other-1", "other", 27)
        native.records = listOf(session, earlier, successor, claude.session("other", 26), current)
        prepareConversation(listOf(current))
        val reads = controller.agentTimeline.sessionReads
        val account = checkNotNull(controller.conversationAccountRef)
        state.retainedConversationStates.agentHistory(account, session.groupIdHex).streamOpened()
        val missing = setOf(successor.messageIdHex)
        reads.projectionRemovals.note(missing, emptySet(), reads.nextSerial)
        reads.learn(emptyList(), left = missing)
        val initial = checkNotNull(runBlocking { controller.readAgentSession(claude.sender) })
        val old = checkNotNull(controller.agentTimeline.itemFor(earlier))
        assertTrue(old !in reads.over)

        native.failingWhen = { query -> query.since == successor.timelineAt }
        val restored = retryOnce(initial, successor.messageIdHex)
        assertEquals(current.messageIdHex, restored.turn?.rowId)
        assertTrue(old in reads.over)
        native.remove(successor)
        load(native.records)
        val next = runBlocking { controller.readAgentSessionAndTurn(claude.sender, restored, reads.begin()) }
        reads.finish(claude.sender, checkNotNull(next))
        assertTrue(old in reads.over)
        val sent = runBlocking { controller.sendAgentRequest(old, AgentRequest.Interrupt(words = "Stop"), "token") }
        assertNull(sent)
        assertStopped()
    }

    /** Mirrors the selector's serial check and waits for the real read loop to issue the retry. */
    private fun retryOnce(
        initial: AgentSelectorRead,
        missing: String,
    ): AgentSelectorRead =
        runBlocking {
            val reads = controller.agentTimeline.sessionReads
            val requests = Channel<Unit>(Channel.CONFLATED)
            val answers = Channel<AgentSelectorRead>(Channel.UNLIMITED)
            val loop =
                launch {
                    agentSelectorReadLoop(requests, { listOf(claude.sender) }) { agent ->
                        val serial = reads.begin()
                        val previous = reads.latest[agent] ?: initial
                        val read = checkNotNull(controller.readAgentSessionAndTurn(agent, previous, serial))
                        reads.finish(agent, read)
                        answers.send(read)
                        read.serial == serial
                    }
                }
            try {
                requests.send(Unit)
                val partial = withTimeout(10_000L) { answers.receive() }
                assertTrue(native.failures > 0)
                assertEquals(initial.turn?.rowId, reads.latest[claude.sender]?.turn?.rowId)
                assertTrue(missing in reads.projectionRemovals)
                assertEquals(initial.serial, partial.serial)
                native.failingWhen = { false }
                val restored = withTimeout(10_000L) { answers.receive() }
                assertTrue(missing !in reads.projectionRemovals)
                assertEquals(restored.began, restored.serial)
                restored
            } finally {
                loop.cancelAndJoin()
            }
        }
}
