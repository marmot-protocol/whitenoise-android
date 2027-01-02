package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.whitenoise.android.state.AGENT_TURN_ITEM
import dev.ipf.whitenoise.android.state.AgentHistory
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures.GROUP_ID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A selector can rediscover a closed session independently of another withdrawn row. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentReturnedWorkTest {
    private val rows = AgentHistoryRows()
    private val native = FakeAgentTimeline()
    private val lookup = AgentHistory().lookup(GROUP_ID, rows.sender)

    /** A session restored during a stream gap can still prove that its earlier turn has ended. */
    @Test
    fun aRestoredClosedSessionCountsAsWork() {
        val session = rows.session("old", 1).finished()
        native.records = listOf(session, rows.turn("active", "new", 2))
        val restored =
            lookup.look(native::read) {
                newest(AGENT_TURN_ITEM)
                returnedWork(setOf(session.messageIdHex))
            }
        assertEquals(session.messageIdHex, restored.single().messageIdHex)
        assertTrue(lookup.isClosed(restored.single()))
    }

    /** A failed timestamp lookup keeps that row withdrawn, without losing the current run or another restoration. */
    @Test
    fun oneFailedProbeDoesNotDiscardOtherResults() {
        val old = rows.turn("old", "first", 1)
        val closed = rows.session("first", 2).finished()
        val current = rows.turn("current", "second", 3)
        native.records = listOf(old, closed, current)
        lookup.look(native::read) { newest(AGENT_TURN_ITEM) }
        var failed = false
        native.failingWhen = { query -> (query.since == old.timelineAt).also { if (it) failed = true } }
        lookup.look(native::read) {
            val shown = newest(AGENT_TURN_ITEM)
            val restored = returnedWork(setOf(old.messageIdHex, closed.messageIdHex))
            assertTrue(failed)
            assertEquals(current.messageIdHex, shown?.messageIdHex)
            assertEquals(closed.messageIdHex, restored.single().messageIdHex)
        }
    }
}
