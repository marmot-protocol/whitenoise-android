package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentHistoryRows
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures.GROUP_ID
import dev.ipf.whitenoise.android.ui.conversation.agent.FakeAgentTimeline
import dev.ipf.whitenoise.android.ui.conversation.agent.agentProjectionEvent
import dev.ipf.whitenoise.android.ui.conversation.agent.finished
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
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

    /**
     * A first search has read every row itself, so it does not start over when the row it pages on from leaves the
     * history. Its caller gets the error, and the next look succeeds.
     */
    @Test
    fun aFirstSearchThatLosesItsCursorFailsOnce() {
        val messages = rows.messages(900, from = 3)
        native.records = listOf(rows.session("s", 1), rows.turn("t", "s", 2)) + messages
        native.afterRead = {
            native.afterRead = {}
            // The newest page has been read, and the next one pages on from its oldest message.
            remove(messages[messages.size - CONVERSATION_WINDOW_MAX_ROWS.toInt()])
        }
        assertThrows(MarmotKitException.Runtime::class.java) { names() }
        assertEquals(1, native.olderPages())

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

    /**
     * A row built from an edit moves when the item's first event arrives, with the same ID and time but an earlier
     * epoch. The turn it stood in front of is then the newest, whether or not the change was announced (#6076).
     */
    @Test
    fun aKnownRowThatMovesNoLongerCountsAsTheNewest() {
        val original = rows.turn("t2", "s", 10).copy(sourceEpoch = 3uL)
        val fromEdit = original.copy(sourceEpoch = 7uL, agentItemFirstEventMissing = true)
        val before = listOf(rows.session("s", 1), rows.turn("t1", "s", 10).copy(sourceEpoch = 5uL), fromEdit)
        for (announced in listOf(true, false)) {
            native.records = before + rows.messages(300, from = 11)
            history.clear()
            assertEquals("s" to "t2", names())

            native.move(original, index = 1)
            if (announced) report(original)
            assertEquals("announced: $announced", "s" to "t1", names())
        }
    }

    /** A known row that moves in front of the newest one becomes it. */
    @Test
    fun aKnownRowThatMovesLaterBecomesTheNewest() {
        val moved = rows.turn("t1", "s", 10).copy(sourceEpoch = 9uL)
        native.records =
            listOf(rows.session("s", 1), moved.copy(sourceEpoch = 3uL), rows.turn("t2", "s", 10)) +
            rows.messages(300, from = 11)
        assertEquals("s" to "t2", names())

        native.move(moved, index = 2)
        report(moved)
        assertEquals("s" to "t1", names())
    }

    /** When the message a search stopped at has moved, the next search does not skip the rows it moved over. */
    @Test
    fun aSearchDoesNotSkipRowsItsStoppingPlaceMovedOver() {
        val stop = rows.output("t", "s", 3).copy(sourceEpoch = 7uL, agentItemFirstEventMissing = true)
        native.records =
            listOf(rows.turn("t", "s", 1)) + rows.messages(1, from = 2) + stop + rows.messages(198, from = 4) +
            rows.session("s", 500)
        assertEquals("s", session()?.agentItem?.session)

        native.move(stop.copy(sourceEpoch = 1uL, agentItemFirstEventMissing = false), index = 0)
        assertEquals("s" to "t", names())
    }

    /** A known row is found among hundreds of later ones of the same second, without searching the history again. */
    @Test
    fun aRowSharingItsSecondWithManyOthersIsReadWithoutAnotherSearch() {
        val second = rows.messages(450, from = 3).map { it.copy(timelineAt = 2uL) }
        native.records = listOf(rows.session("s", 1), rows.turn("t", "s", 2)) + second + rows.messages(300, from = 600)
        assertEquals("s" to "t", names())
        val older = native.olderPages()
        repeat(5) { assertEquals("s" to "t", names()) }
        assertEquals(older, native.olderPages())

        native.records = native.records.filterNot { it.agentItem?.turn == "t" }
        assertEquals("a removed row is still noticed", "s" to null, names())
    }

    /** Before a request, a stored row the change stream has yet to name is found among the newest messages. */
    @Test
    fun confirmingFindsAStoredRowBeforeItsAnnouncement() {
        native.records =
            listOf(rows.session("s", 1), rows.turn("t", "s", 2)) + rows.messages(1_000, from = 3)
        assertEquals("s" to "t", names())
        val older = native.olderPages()
        assertEquals("s" to "t", confirmedNames())
        assertEquals("a chat without news needs no older page", older, native.olderPages())

        native.put(rows.turn("t2", "s", 900), index = 900)
        assertEquals("s" to "t2", confirmedNames())
        native.put(rows.session("s2", 901), index = 901)
        assertEquals("s2" to "t2", confirmedNames())
    }

    /** One further back is found when the newest messages belong to it. */
    @Test
    fun confirmingFindsTheTurnTheNewestMessagesBelongTo() {
        native.records = listOf(rows.session("s", 1), rows.turn("t", "s", 2)) + rows.messages(1_000, from = 10)
        assertEquals("s" to "t", names())
        native.records =
            native.records.take(2) + rows.turn("t2", "s", 3) + native.records.drop(2) + rows.output("t2", "s", 2_000)
        assertEquals("s" to "t2", confirmedNames())
    }

    /**
     * A turn whose row was missing in earlier checks is found once MDK stores it unannounced, wherever it lands: more
     * than a page back, right before its first message, after it within the same second, or many pages before it
     * (#6076). Until then a check reads back to the known turn each time, and never the history again.
     */
    @Test
    fun confirmingFindsATurnThatWasMissingBefore() {
        val before = listOf(rows.session("s", 1), rows.turn("t", "s", 2)) + rows.messages(300, from = 10)
        for ((stored, index) in listOf(399 to before.size, 400 to before.size + 1, 3 to 2)) {
            history.clear()
            native.records = before + List(1_000) { rows.output("t2", "s", 400 + it) }
            assertEquals("s" to "t", names())
            assertEquals("s" to "t", confirmedNames())
            native.queries.clear()
            repeat(3) { assertEquals("s" to "t", confirmedNames()) }
            val checks = native.queries.toList()

            native.put(rows.turn("t2", "s", stored), index)
            assertEquals("stored at $stored", "s" to "t2", confirmedNames())
            // New messages, the newest page, two pages from the turn's first message to the known turn, and both rows.
            assertEquals(3 * 6, checks.size)
        }
    }

    /** A session whose row was missing in an earlier check is found the same way. */
    @Test
    fun confirmingFindsASessionThatWasMissingBefore() {
        native.records = listOf(rows.session("s", 1)) + rows.messages(300, from = 10)
        assertEquals("s", session()?.agentItem?.session)
        native.records = native.records + List(300) { rows.output("t2", "s2", 400 + it) }
        assertEquals("s", confirmedSession())

        native.put(rows.session("s2", 399), index = 301)
        assertEquals("s2", confirmedSession())
    }

    /**
     * When a bounded number of pages reaches neither the missing turn's row nor the known turn, the check fails each
     * time instead of passing the known turn or searching on. The row settles it, and so does work in a known turn.
     */
    @Test
    fun confirmingFailsWhileAMissingTurnCannotBeSettled() {
        val before = listOf(rows.session("s", 1), rows.turn("t", "s", 2)) + rows.messages(5_000, from = 10)
        native.records = before + rows.output("t2", "s", 6_000)
        assertEquals("s" to "t", names())
        repeat(3) {
            native.queries.clear()
            val refused = assertThrows(IllegalStateException::class.java) { confirmedNames() }
            assertEquals(UNSETTLED_AGENT_WORK, refused.message)
            // New messages, the newest page and the current session's row, whose turn the pages lead back to.
            assertEquals(3 + AGENT_CHECK_PAGES, native.queries.size)
        }
        native.put(rows.turn("t2", "s", 5_999), index = before.size)
        assertEquals("s" to "t2", confirmedNames())
    }

    /** A check is about the rows its caller acts on, so missing work of another kind or session does not affect it. */
    @Test
    fun confirmingIgnoresMissingWorkItIsNotAbout() {
        native.records =
            listOf(rows.session("s", 1), rows.turn("t", "s", 2)) + rows.messages(5_000, from = 10) +
            rows.output("t2", "s", 6_000)
        assertEquals("s" to "t", names())
        assertEquals("a session, with a turn missing", "s", confirmedSession())

        native.records = native.records.dropLast(1) + rows.output("t2", "other", 6_000)
        history.clear()
        assertEquals("s" to "t", names())
        val turn =
            look {
                confirm(AGENT_TURN_ITEM, session = "s")
                newest(AGENT_TURN_ITEM, "s")
            }
        assertEquals("a turn, with another session's missing", "t", turn?.agentItem?.turn)
    }

    /** Late messages of a turn that began before the known one say nothing about it, so nothing is searched. */
    @Test
    fun confirmingIgnoresWorkThatBeganBeforeTheKnownRow() {
        native.records =
            listOf(rows.output("t0", "s", 1), rows.session("s", 2), rows.turn("t", "s", 3)) +
            rows.messages(5_000, from = 10) + rows.output("t0", "s", 6_000)
        assertEquals("s" to "t", names())
        native.queries.clear()
        assertEquals("s" to "t", confirmedNames())
        assertEquals("new messages, the newest page and both rows", 4, native.queries.size)
    }

    /** A row older than all known ones, next to where a missing turn began, does not start a search in each check. */
    @Test
    fun confirmingIgnoresRowsOlderThanTheKnownOnes() {
        // The search for "s" ends with the second page, whose oldest message is that session's row.
        native.records =
            listOf(rows.session("old", 1)) + rows.messages(99, from = 2) + rows.session("s", 200) +
            List(399) { rows.output("t2", "s2", 201 + it) }
        assertEquals("s", session()?.agentItem?.session)
        assertEquals("s", confirmedSession())
        val older = native.olderPages()
        repeat(3) { assertEquals("s", confirmedSession()) }
        assertEquals(older, native.olderPages())
    }

    /**
     * The current session is the newest open one, whatever finished or unnamed rows follow it, for display, a request
     * and a prompt alike. Only when none is open is it the newest row (#6056).
     */
    @Test
    fun theCurrentSessionIsTheNewestOpenOne() {
        val placeholder = rows.placeholder(600)
        native.records = listOf(rows.session("s1", 1)) + rows.messages(500, from = 2) + placeholder
        assertCurrent("s1")

        put(rows.session("s2", 550), index = 501)
        assertCurrent("s2")
        put(rows.session("s2", 550, version = 2).finished())
        assertCurrent("s1")
        put(rows.session("s1", 1, version = 2).finished())
        assertCurrent(null)
        assertEquals(placeholder.messageIdHex, look { currentSession() }?.messageIdHex)

        put(rows.session("s1", 1, version = 3))
        assertCurrent("s1")
    }

    /** A chat with only the unnamed row shows it, even when another agent has an open session there. */
    @Test
    fun aPlaceholderAloneIsTheCurrentSession() {
        val placeholder = rows.placeholder(5)
        native.records = listOf(AgentHistoryRows("ab".repeat(32)).session("other", 1), placeholder)
        repeat(2) { assertEquals(placeholder.messageIdHex, look { currentSession() }?.messageIdHex) }
        assertCurrent(null)

        native.records = native.records.take(1)
        assertEquals(null, look { currentSession() })
    }

    /** Deleted and invalidated rows are never the current session, open or not. */
    @Test
    fun deletedAndInvalidatedSessionsAreNotCurrent() {
        val invalidated = rows.session("invalidated", 4).copy(invalidationStatus = "stale")
        val deleted = rows.session("deleted", 3).copy(deleted = true)
        native.records =
            listOf(rows.session("s0", 1), rows.session("s1", 2), deleted, invalidated, rows.placeholder(5))
        assertCurrent("s1")

        put(rows.session("s1", 2, version = 2).copy(deleted = true))
        assertCurrent("s0")
        put(rows.placeholder(5).copy(deleted = true))
        put(rows.session("s0", 1, version = 2).copy(invalidationStatus = "stale"))
        assertCurrent(null)
        assertEquals(null, look { currentSession() })
    }

    /** An open session is found behind pages of finished ones, which later looks do not read again. */
    @Test
    fun anOpenSessionIsFoundBehindManyFinishedOnes() {
        native.records = listOf(rows.session("s", 1)) + List(1_000) { rows.session("done-$it", 2 + it).finished() }
        assertCurrent("s")
        native.queries.clear()
        assertEquals("s", look { currentSession() }?.agentItem?.session)
        assertEquals("new messages, the newest session and the open one", 3, native.queries.size)
    }

    /** A look nearby stops after a fixed number of pages, and later ones read none. Any other look reads on. */
    @Test
    fun onlyTheSearchNearbyIsBounded() {
        val placeholder = rows.placeholder(9_000)
        native.records = listOf(rows.session("s", 1)) + rows.messages(5_000, from = 2) + placeholder
        repeat(3) {
            assertEquals(placeholder.messageIdHex, look { currentSession(nearby = true) }?.messageIdHex)
            assertEquals(AGENT_CHECK_PAGES, native.olderPages())
        }
        repeat(2) { assertCurrent("s") }
        assertEquals("s", look { currentSession(nearby = true) }?.agentItem?.session)
        assertEquals("no page is read twice", 25, native.olderPages())
    }

    /**
     * The newest turn still running is found behind another session's ended turns, one of which never reported its end.
     * Later looks read no ended turn again, until the change stream names it.
     */
    @Test
    fun aRunningTurnIsFoundBehindAnotherSessionsEndedOnes() {
        val running = rows.turn("a1", "a", 2)
        val ended = List(300) { rows.turn("b$it", "b", 5 + it).finished() } + rows.turn("b300", "b", 400).finished()
        native.records = listOf(running, rows.turn("lost", "b", 4)) + ended
        assertEquals(running.messageIdHex, openTurn())
        native.queries.clear()
        assertEquals(running.messageIdHex, openTurn())
        assertEquals("new messages, the newest turn and the running one", 3, native.queries.size)

        put(running.finished())
        assertNull("a replaced turn is not running", openTurn())
        put(rows.turn("b300", "b", 400, version = 2))
        assertEquals("a turn that runs again", ended.last().messageIdHex, openTurn())
    }

    /** That search stops after a fixed number of pages, and later ones read none. */
    @Test
    fun theSearchForARunningTurnIsBounded() {
        val far = listOf(rows.turn("a1", "a", 1)) + rows.messages(5_000, from = 2)
        native.records = far + rows.turn("b1", "b", 9_000).finished()
        repeat(3) {
            assertNull(openTurn())
            assertEquals(AGENT_CHECK_PAGES, native.olderPages())
        }
    }

    /** A turn that a closed session left open is passed for the running one behind it. */
    @Test
    fun anOpenTurnOfAClosedSessionIsPassed() {
        val running = rows.turn("a1", "a", 2)
        native.records = listOf(rows.session("a", 1), running) + rows.messages(300, from = 3) + leftOpen()
        assertEquals(running.messageIdHex, openTurn())
    }

    /** So is one whose closed session's row is further back than the search goes. */
    @Test
    fun anOpenTurnOfASessionClosedFarBackIsPassed() {
        val running = rows.turn("a1", "a", 5_001)
        val far = listOf(rows.session("old", 1).finished()) + rows.messages(4_000, from = 2)
        val near = listOf(rows.session("a", 5_000), running, rows.turn("o1", "old", 5_002))
        native.records = far + near + rows.turn("b1", "b", 5_003).finished()
        assertEquals(running.messageIdHex, openTurn())
    }

    /** So is one that disappeared while its row is still stored, as the newest turn or behind an ended one. */
    @Test
    fun anOpenTurnThatDisappearedIsPassed() {
        val running = rows.turn("a1", "a", 1)
        val expired = rows.turn("b1", "b", 2)
        val ended = rows.turn("c1", "c", 3).finished()
        for (newest in listOf(expired, ended)) {
            native.records = listOf(running, expired, ended).filter { it.timelineAt <= newest.timelineAt }
            val behind = look { openTurnBehind(newest, disappeared = { it.messageIdHex == expired.messageIdHex }) }
            assertEquals(running.messageIdHex, behind?.messageIdHex)
        }
    }

    /** The search goes no further back for having passed one. */
    @Test
    fun theSearchPastAClosedSessionsTurnIsBounded() {
        native.records = listOf(rows.turn("a1", "a", 1)) + rows.messages(5_000, from = 2) + leftOpen()
        repeat(3) {
            assertNull(openTurn())
            assertEquals(AGENT_CHECK_PAGES, native.olderPages())
        }
    }

    /** An open turn of a closed session, and after it an ended turn of another. */
    private fun leftOpen() =
        listOf(
            rows.session("old", 9_000).finished(),
            rows.turn("o1", "old", 9_001),
            rows.turn("b1", "b", 9_002).finished(),
        )

    /** An agent without an open session has its history read to the start once, however often it writes after that. */
    @Test
    fun aMissingOpenSessionIsLookedForOnce() {
        val placeholder = rows.placeholder(2)
        native.records = listOf(rows.session("s", 1).finished(), placeholder) + rows.messages(5_000, from = 3)
        assertCurrent(null)
        val older = native.olderPages()
        repeat(5) {
            put(rows.messages(1, from = 6_000 + it).single())
            assertCurrent(null)
        }
        assertEquals(placeholder.messageIdHex, look { currentSession() }?.messageIdHex)
        assertEquals(older, native.olderPages())
    }

    /** The open session keeps its own running turn although a newer session and its turn have finished (#6056). */
    @Test
    fun theOpenSessionKeepsItsOwnTurn() {
        val turn = rows.turn("t1", "s1", 2)
        native.records =
            listOf(rows.session("s1", 1), turn, rows.session("s2", 3).finished(), rows.turn("t2", "s2", 4).finished())
        assertEquals("s1" to turn.messageIdHex, look { modelSession() }?.let { it.session to it.activeTurnRowId })

        put(turn.finished())
        assertEquals("s1" to null, look { modelSession() }?.let { it.session to it.activeTurnRowId })
    }

    /** An open session without a turn of its own has none looked for behind its row, however long the history is. */
    @Test
    fun aMissingOwnTurnReadsNoOlderPages() {
        val ended = listOf(rows.session("s1", 6_000).finished(), rows.turn("t1", "s1", 6_001).finished())
        native.records = rows.messages(5_000, from = 1) + ended + rows.session("s2", 6_002)
        assertEquals("s2" to null, look { modelSession() }?.let { it.session to it.activeTurnRowId })
        assertEquals(0, native.olderPages())
    }

    /** The own turn is still found when a newer one moves behind it, or when an edit put the session's row after it. */
    @Test
    fun theOwnTurnIsFoundAroundMovedRows() {
        val turn = rows.turn("t1", "s", 10).copy(sourceEpoch = 5uL)
        val moved = rows.turn("t2", "s", 10).copy(sourceEpoch = 3uL)
        val fromEdit = moved.copy(sourceEpoch = 7uL, agentItemFirstEventMissing = true)
        native.records = listOf(rows.session("s", 1), turn, fromEdit) + rows.messages(300, from = 11)
        assertEquals(fromEdit.messageIdHex, look { modelSession() }?.activeTurnRowId)
        native.move(moved, index = 1)
        assertEquals("moved", turn.messageIdHex, look { modelSession() }?.activeTurnRowId)

        history.clear()
        val late = rows.session("s", 400).copy(agentItemFirstEventMissing = true)
        native.records = listOf(turn) + rows.messages(300, from = 11) + late
        assertEquals("late session row", turn.messageIdHex, look { modelSession() }?.activeTurnRowId)
    }

    /** A check that finds the far running session only after counting it as missing is refused once, then passes. */
    @Test
    fun aFarSessionFoundByTheCheckItselfRefusesOnce() {
        native.records =
            listOf(rows.session("s", 1), rows.turn("t", "s", 2)) + List(5_000) { rows.output("t", "s", 3 + it) } +
            rows.placeholder(9_000)
        look { currentSession(nearby = true) }
        val refused = assertThrows(IllegalStateException::class.java) { look { modelSession() } }
        assertEquals(UNSETTLED_AGENT_WORK, refused.message)
        assertEquals("s", look { modelSession() }?.session)
    }

    /** A stored turn that replaced the open session's own is found although another session's turn is newer. */
    @Test
    fun confirmingFindsTheOpenSessionsTurnBehindAnothers() {
        native.records =
            listOf(rows.session("s1", 1), rows.turn("t1", "s1", 2)) + rows.messages(300, from = 10) +
            List(500) { rows.output("next", "s1", 400 + it) } +
            listOf(rows.session("s2", 901).finished(), rows.turn("t2", "s2", 902).finished()) +
            rows.output("next", "s1", 903)
        assertEquals(rows.turn("t1", "s1", 2).messageIdHex, look { modelSession() }?.activeTurnRowId)

        val next = rows.turn("next", "s1", 399)
        native.put(next, index = 302)
        assertEquals(next.messageIdHex, look { modelSession() }?.activeTurnRowId)
    }

    /** A stored session that replaced the open one is found before a request although a finished row is newer. */
    @Test
    fun confirmingFindsAReplacementOlderThanAFinishedRow() {
        native.records =
            listOf(rows.session("s1", 1)) + List(300) { rows.output("t2", "s2", 100 + it) } + rows.placeholder(500) +
            rows.output("t2", "s2", 501)
        assertCurrent("s1")

        native.put(rows.session("s2", 99), index = 1)
        assertCurrent("s2", unconfirmed = "s1")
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
        report(row)
    }

    /** Announces [row] as the chat's change stream does. */
    private fun report(row: TimelineMessageRecordFfi) =
        history.changed(
            agentProjectionEvent(GROUP_ID, TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.AGENT_ITEM, row)),
        )

    /** Takes [row] out of the history without a word from the change stream, so only the next lookup can notice. */
    private fun remove(row: TimelineMessageRecordFfi) = native.remove(row)

    /** One look at the history through the agent's lookup. */
    private fun <T> look(block: AgentRowLookup.Look.() -> T): T {
        val lookup = history.lookup(GROUP_ID, rows.sender)
        return lookup.look(native::read, block)
    }

    /** The row of the turn still running behind the newest one, or of the newest one while it is open. */
    private fun openTurn(): String? {
        val turn =
            look {
                val newest = newest(AGENT_TURN_ITEM)
                newest?.takeIf { it.agentItem?.isOpen == true } ?: openTurnBehind(newest)
            }
        return turn?.messageIdHex
    }

    /** The newest usable session row. */
    private fun session() = look { newest(AGENT_SESSION_ITEM) }

    /** Checks that display, unless it still shows [unconfirmed], a request and a prompt all find [session] current. */
    private fun assertCurrent(
        session: String?,
        unconfirmed: String? = session,
    ) {
        assertEquals("shown", unconfirmed, look { currentSession() }?.agentItem?.session)
        val requested =
            look {
                confirm(AGENT_SESSION_ITEM)
                currentSession()
            }
        assertEquals("requested", session, requested?.agentItem?.session)
        assertEquals("prompted", session, look { modelSession() }?.session)
    }

    /** The names of the newest session and turn. */
    private fun names(): Pair<String?, String?> = look { newestNames() }

    /** The names of the newest session and turn, as a request that is about to be sent reads them. */
    private fun confirmedNames(): Pair<String?, String?> =
        look {
            confirm(AGENT_SESSION_ITEM, AGENT_TURN_ITEM)
            newestNames()
        }

    /** The name of the newest session, as a request about its settings reads it. */
    private fun confirmedSession(): String? =
        look {
            confirm(AGENT_SESSION_ITEM)
            newest(AGENT_SESSION_ITEM)?.agentItem?.session
        }

    /** The names of the newest session and turn in this look. */
    private fun AgentRowLookup.Look.newestNames(): Pair<String?, String?> {
        val session = newest(AGENT_SESSION_ITEM)
        return session?.agentItem?.session to newest(AGENT_TURN_ITEM)?.agentItem?.turn
    }

    /** The versions of the newest session and turn. */
    private fun versions(): Pair<ULong?, ULong?> =
        look {
            val session = newest(AGENT_SESSION_ITEM)
            session?.agentItem?.version to newest(AGENT_TURN_ITEM)?.agentItem?.version
        }
}
