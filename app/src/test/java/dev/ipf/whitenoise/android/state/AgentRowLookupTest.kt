package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentHistoryRows
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures.GROUP_ID
import dev.ipf.whitenoise.android.ui.conversation.agent.FakeAgentTimeline
import dev.ipf.whitenoise.android.ui.conversation.agent.agentProjectionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What one agent's row lookup reads from a long history, and that it still finds the rows MDK calls newest (#5947). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentRowLookupTest {
    private val rows = AgentHistoryRows()
    private val native = FakeAgentTimeline()
    private val history = AgentHistory()

    /** Follows the chat, so the lookup is kept between looks. */
    @Before
    fun openStream() = history.streamOpened()

    /** After the first lookup, twenty updates of a turn followed by 10,000 messages read no older page. */
    @Test
    fun updatesOfALongTurnReadNoOlderPages() {
        native.records = listOf(rows.session("s", 1), rows.turn("t", "s", 2)) + rows.messages(10_000, from = 3)
        assertEquals(1uL to 1uL, versions())
        val first = native.queries.size
        val older = native.olderPages()
        assertTrue("the first lookup pages back", older >= 49)

        repeat(20) { update ->
            put(rows.turn("t", "s", 2, version = update + 2))
            put(rows.messages(1, from = 10_003 + update).single())
            assertEquals(1uL to (update + 2).toULong(), versions())
        }
        assertEquals(older, native.olderPages())
        // Each look reads the messages after the newest one and the current version of the two rows.
        assertEquals(first + 20 * 3, native.queries.size)
    }

    /** A chat whose agent has neither a session nor a turn is read to its start once, then only at its end. */
    @Test
    fun missingRowsAreLookedForOnce() {
        native.records = rows.messages(1_000, from = 1)
        assertEquals(null to null, versions())
        val older = native.olderPages()
        repeat(5) {
            put(rows.messages(1, from = 2_000 + it).single())
            assertEquals(null to null, versions())
        }
        assertEquals(older, native.olderPages())
    }

    /** New rows replace the known ones, and deleted ones fall back to the rows before them. */
    @Test
    fun newAndDeletedRowsShowTheRightState() {
        native.records = listOf(rows.session("s1", 1), rows.turn("t1", "s1", 2)) + rows.messages(500, from = 3)
        assertEquals("s1" to "t1", names())
        val older = native.olderPages()

        put(rows.session("s2", 600))
        assertEquals("s2" to "t1", names())
        put(rows.turn("t2", "s2", 601))
        assertEquals("s2" to "t2", names())
        put(rows.turn("t2", "s2", 601, version = 2).copy(deleted = true))
        assertEquals("s2" to "t1", names())
        assertEquals("a known row needs no older page", older, native.olderPages())

        remove(rows.session("s2", 600))
        assertEquals("s1" to "t1", names())
    }

    /** A row that lands among older messages is found although no newer message leads to it. */
    @Test
    fun aRowThatLandsLateIsFound() {
        native.records = listOf(rows.session("s", 1)) + rows.messages(500, from = 10)
        assertEquals("s" to null, names())

        put(rows.turn("late", "s", 5), index = 1)
        assertEquals("s" to "late", names())
        put(rows.session("later", 6), index = 2)
        assertEquals("later" to "late", names())
    }

    /** A late row older than the known one changes nothing, and is not looked for again. */
    @Test
    fun aLateRowOlderThanTheKnownOneIsIgnored() {
        native.records = rows.messages(500, from = 1) + rows.session("s", 600) + rows.messages(300, from = 601)
        assertEquals("s", session()?.agentItem?.session)

        put(rows.session("older", 0), index = 0)
        assertEquals("s", session()?.agentItem?.session)
        val older = native.olderPages()
        put(rows.session("older", 0, version = 2), index = 0)
        assertEquals("s", session()?.agentItem?.session)
        assertEquals(older, native.olderPages())
    }

    /** When the newest message seen has left the history, MDK refuses it as a cursor and the lookup starts over. */
    @Test
    fun aCursorThatLeftTheHistoryStartsOver() {
        val tail = rows.messages(3, from = 10)
        native.records = listOf(rows.session("s", 1), rows.turn("t", "s", 2)) + tail
        assertEquals("s" to "t", names())

        native.records = native.records - tail.last()
        assertEquals("s" to "t", names())
    }

    /** A search that fails part of the way keeps what it read, and the next one goes on from there. */
    @Test
    fun aFailedSearchResumesWhereItStopped() {
        native.records = listOf(rows.turn("t", "s", 1)) + rows.messages(900, from = 2) + rows.session("s", 1_000)
        native.failingOlderPages = true
        look {
            assertEquals("s", newest(AGENT_SESSION_ITEM)?.agentItem?.session)
            val failure = assertThrows(IllegalStateException::class.java) { newest(AGENT_TURN_ITEM) }
            assertEquals("native read failed", failure.message)
        }
        native.failingOlderPages = false
        native.queries.clear()
        assertEquals("s" to "t", names())
        assertTrue(
            "the newest page is not read again",
            native.queries.none { it.beforeMessageId == null && it.afterMessageId == null && it.since == null },
        )
    }

    /** A search within one session skips the turns of others, and one without paging stops at what was read. */
    @Test
    fun searchesHonourTheirSessionAndReach() {
        native.records =
            listOf(rows.turn("t1", "s1", 1)) + rows.messages(300, from = 2) +
            listOf(rows.session("s1", 400), rows.session("s2", 401), rows.turn("t2", "s2", 402))
        look {
            assertEquals("s2", newest(AGENT_SESSION_ITEM)?.agentItem?.session)
            assertEquals("t2", newestSoFar(AGENT_TURN_ITEM)?.agentItem?.turn)
        }
        assertEquals(0, native.olderPages())
        look { assertEquals("t1", newest(AGENT_TURN_ITEM, session = "s1")?.agentItem?.turn) }
    }

    /** Lookups are kept while any stream of the chat is open, one per agent, and dropped with the last stream. */
    @Test
    fun lookupsLastAsLongAsAStreamIsOpen() {
        val kept = history.lookup(GROUP_ID, rows.sender)
        assertSame(kept, history.lookup(GROUP_ID, rows.sender.uppercase()))
        assertNotSame(kept, history.lookup(GROUP_ID, "ab".repeat(32)))

        history.streamOpened()
        history.streamClosed()
        assertSame(kept, history.lookup(GROUP_ID, rows.sender))
        history.streamClosed()
        assertNotSame(history.lookup(GROUP_ID, rows.sender), history.lookup(GROUP_ID, rows.sender))
    }

    /** Applies [row] to the history and reports it as the chat's change stream does. */
    private fun put(
        row: TimelineMessageRecordFfi,
        index: Int = native.records.size,
    ) {
        native.put(row, index)
        history.changed(
            agentProjectionEvent(GROUP_ID, TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.AGENT_ITEM, row)),
        )
    }

    /** Takes [row] out of the history without a word from the change stream, so only the next lookup can notice. */
    private fun remove(row: TimelineMessageRecordFfi) = native.remove(row)

    /** One look at the history through the agent's lookup. */
    private fun <T> look(block: AgentRowLookup.Look.() -> T): T {
        val lookup = history.lookup(GROUP_ID, rows.sender)
        return lookup.look(native::read, block)
    }

    /** The newest usable session row. */
    private fun session() = look { newest(AGENT_SESSION_ITEM) }

    /** The names of the newest session and turn. */
    private fun names(): Pair<String?, String?> =
        look {
            val session = newest(AGENT_SESSION_ITEM)
            session?.agentItem?.session to newest(AGENT_TURN_ITEM)?.agentItem?.turn
        }

    /** The versions of the newest session and turn. */
    private fun versions(): Pair<ULong?, ULong?> =
        look {
            val session = newest(AGENT_SESSION_ITEM)
            session?.agentItem?.version to newest(AGENT_TURN_ITEM)?.agentItem?.version
        }
}
