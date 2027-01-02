package dev.ipf.whitenoise.android.ui.conversation.agent

import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the chat keeps of its agents' turns between their reads, and which turn rows a new activity page removed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentSessionReadsTest {
    private val reads = AgentSessionReads()
    private val running = turn("a", AgentItemState.Running)
    private val ended = running.copy(version = 2, state = AgentItemState.Done)

    /** A read that found the session but not the turn keeps what was learned while it ran. */
    @Test
    fun aFailedTurnReadKeepsWhatWasLearnedSince() {
        val last = finish(running)
        reads.begin()
        reads.learn(listOf(ended))
        reads.finish(AGENT, last.copy(activity = 9uL))
        assertEquals(ended, reads.latest.getValue(AGENT).turn)
        assertEquals(emptyList<AgentItem>(), open())
        assertEquals(9uL, reads.latest.getValue(AGENT).activity)
    }

    /** A read that began before a turn ended, or before its row left the chat, does not bring that turn back. */
    @Test
    fun aReadFromBeforeAChangeTakesTheChangeOver() {
        val whileEnding = AgentSelectorRead(null, running, 0uL, serial = reads.begin())
        reads.learn(listOf(ended))
        reads.finish(AGENT, whileEnding)
        assertEquals(emptyList<AgentItem>(), open())

        val next = turn("b", AgentItemState.Running)
        val whileLeaving = AgentSelectorRead(null, next, 0uL, serial = reads.begin())
        reads.projectionRemovals.note(removed = setOf(next.rowId), usable = emptySet(), nextRead = reads.nextSerial)
        reads.learn(emptyList(), left = setOf(next.rowId))
        reads.finish(AGENT, whileLeaving)
        assertEquals(emptyList<AgentItem>(), open())
        assertTrue(next.rowId in reads.projectionRemovals)

        finish(next)
        assertEquals("a later read found the row again", listOf(next), open())
        assertFalse(next.rowId in reads.projectionRemovals)
    }

    /** A page departure can be disproved by a read. A subsequent deletion must withdraw the run again. */
    @Test
    fun anExplicitRemovalAfterAPageDepartureRejectsAnInFlightRead() {
        finish(running)
        val removed = setOf(running.rowId)
        reads.learn(emptyList(), left = removed)
        finish(running)
        assertEquals(listOf(running), open())
        val stale = AgentSelectorRead(null, running, 0uL, serial = reads.begin())
        reads.learn(emptyList(), invalidated = removed)
        assertEquals(emptyList<AgentItem>(), open())
        reads.finish(AGENT, stale)
        assertEquals(emptyList<AgentItem>(), open())
        assertEquals(reads.nextSerial, reads.windowRemovals[running.rowId])
    }

    /** Both sources must predate the read that restores a turn. */
    @Test
    fun aNewerWindowRemovalWinsOverAnOlderProjectionRemoval() {
        val id = running.rowId
        reads.projectionRemovals.note(removed = setOf(id), usable = emptySet(), nextRead = reads.nextSerial)
        val reading = AgentSelectorRead(null, running, 0uL, serial = reads.begin())
        reads.learn(emptyList(), left = setOf(id))
        reads.finish(AGENT, reading)

        assertTrue(id in reads.absentRows)
        assertTrue(id in reads.projectionRemovals)
        assertEquals(emptyList<AgentItem>(), open())
        finish(running)
        assertFalse(id in reads.absentRows)
        assertFalse(id in reads.projectionRemovals)
    }

    /** Restoring a row keeps the same read's evidence that its session no longer has a running turn. */
    @Test
    fun aRestoringReadKeepsEvidenceThatTheSessionClosed() {
        finish(running)
        val id = running.rowId
        reads.projectionRemovals.note(removed = setOf(id), usable = emptySet(), nextRead = reads.nextSerial)
        reads.learn(emptyList(), left = setOf(id))
        assertTrue(id in reads.projectionRemovals)
        assertEquals(emptyList<AgentItem>(), open())

        val restored =
            AgentSelectorRead(
                session = null,
                turn = running,
                activity = 0uL,
                turns = emptyList(),
                checked = mapOf(id to running.version),
                serial = reads.begin(),
            )
        reads.finish(AGENT, restored)
        assertFalse(id in reads.projectionRemovals)
        assertEquals(emptyList<AgentItem>(), mergeAgentTurns(emptyList(), reads.latest, reads.met, over = reads.over))
        assertTrue(reads.latest.getValue(AGENT).hasChecked(running))
    }

    /**
     * A turn that ends in the same moment and sorts after the running one hides it until a read has ordered them, so
     * another read is asked for, whether it is met after a read or during one.
     */
    @Test
    fun aHiddenRunningTurnIsReadAgain() {
        finish(running)
        val other = turn("b", AgentItemState.Done)
        assertTrue(reads.learn(listOf(other)))
        assertEquals(listOf(running.rowId, other.rowId), reads.turnsToCheck(AGENT, emptyList()).map { it.rowId })
        val ordered = AgentSelectorRead(null, running, 0uL, checked = mapOf(other.rowId to 1L), serial = reads.begin())
        assertFalse(reads.finish(AGENT, ordered))
        assertEquals(listOf(running), open())
        assertFalse(reads.learn(listOf(other)))

        val during = AgentSelectorRead(null, running, 0uL, serial = reads.begin())
        val third = turn("c", AgentItemState.Done)
        reads.learn(listOf(third))
        assertTrue(reads.finish(AGENT, during))
        assertEquals(running, reads.turnsToCheck(AGENT, emptyList()).first())
    }

    @Test
    fun aTurnProvedEndedWhileReadingRequestsAnotherSearch() {
        val found = running.copy(timelineAt = 3uL, sourceEpoch = 1uL)
        val later = turn("b", AgentItemState.Done).copy(timelineAt = 5uL, sourceEpoch = 1uL)
        val justBeforeHistoryLearnedEnding =
            AgentSelectorRead(null, found, 0uL, serial = reads.begin())
        reads.over.learn(listOf(found, later))

        assertTrue(reads.finish(AGENT, justBeforeHistoryLearnedEnding))
        val other = running.copy(rowId = "c", session = "other")
        val next = AgentSelectorRead(null, other, 0uL, serial = reads.begin())
        assertFalse(reads.finish(AGENT, next))
        assertEquals(listOf(other), open())
    }

    /** A session-only fallback keeps the cached turn but leaves retry timing to the failure backoff. */
    @Test
    fun aSessionOnlyFallbackDoesNotRepeatTheEndingSearch() {
        val found = running.copy(timelineAt = 3uL, sourceEpoch = 1uL)
        val later = turn("b", AgentItemState.Done).copy(timelineAt = 5uL, sourceEpoch = 1uL)
        val cached = finish(found)
        reads.over.learn(listOf(found, later))
        assertTrue(found in reads.over)

        for (activity in 5uL..7uL) {
            reads.begin()
            val fallback = cached.withSessionOf(AgentSelectorRead(null, null, activity))
            assertFalse("a failed turn lookup must keep the retry backoff", reads.finish(AGENT, fallback))
            assertEquals(activity, reads.latest.getValue(AGENT).activity)
        }
    }

    /** A turn known only from history stays ended when its replacement vanishes during failed reads. */
    @Test
    fun aReplacedTurnKnownOnlyFromHistoryKeepsItsEnding() {
        val unseenRunning = running.copy(timelineAt = 3uL, sourceEpoch = 1uL)
        val replacement = turn("b", AgentItemState.Done).copy(timelineAt = 5uL, sourceEpoch = 1uL)
        finish(unseenRunning)
        reads.finish(AGENT, null)
        reads.learn(listOf(replacement))
        assertEquals(listOf(unseenRunning), reads.lost[AGENT])
        assertTrue(unseenRunning in reads.over)
        assertTrue(reads.over.isOver(unseenRunning.rowId, unseenRunning.namedSession) { _, _ -> false })
    }

    /** A read that could not look into one session tells about the others, and leaves that one as it was. */
    @Test
    fun aSessionThatCouldNotBeReadStaysAsItWas() {
        val other = turn("o", AgentItemState.Running).copy(session = "other")
        val last = AgentSelectorRead(null, running, 0uL, turns = listOf(other, running), serial = reads.begin())
        reads.finish(AGENT, last)
        val next = turn("b", AgentItemState.Running).copy(timelineAt = 5uL)
        val partial =
            AgentSelectorRead(
                session = null,
                turn = next,
                activity = 5uL,
                checked = mapOf(running.rowId to running.version),
                serial = last.serial,
                unread = setOf("other"),
            )
        reads.finish(AGENT, partial)
        val result = reads.latest.getValue(AGENT)
        assertEquals(listOf(other, next), result.turns)
        assertEquals(next, result.turn)
        assertEquals("the read is still due", last.serial, result.serial)
    }

    /**
     * A read whose look into a session failed asks for no other one when a turn of that session hides the one it found,
     * since it is repeated anyway. The hidden turn is kept once, in its newest version, for the next read to look for.
     */
    @Test
    fun aTurnHiddenAfterEachPartlyFailedReadIsKeptOnce() {
        val serial = finish(turn("o", AgentItemState.Done).copy(session = "other")).serial
        reads.learn(listOf(turn("b", AgentItemState.Done)))
        repeat(3) { times ->
            val found = running.copy(version = times + 1L)
            val partial = AgentSelectorRead(null, found, 0uL, serial = serial, unread = setOf(running.session))
            assertFalse(reads.finish(AGENT, partial.copy(began = reads.begin())))
            assertEquals(listOf(found), reads.lost[AGENT])
        }
    }

    /** A read that found a running turn, but could not look further back for others, tells about the one it found. */
    @Test
    fun aReadThatFailedFurtherBackKeepsTheTurnItFound() {
        val serial = finish(ended).serial
        val other = turn("o", AgentItemState.Running).copy(session = "other")
        val partial = AgentSelectorRead(null, ended, 0uL, turns = listOf(other, ended), serial = serial)
        assertFalse(reads.finish(AGENT, partial.copy(began = reads.begin())))
        assertEquals(listOf(other), open())
        assertEquals("the read is still due", serial, reads.latest.getValue(AGENT).serial)
    }

    /** A row that leaves can have moved, so an open turn's asks for one read, which has the last word. */
    @Test
    fun anOpenTurnThatLeavesAsksForOneRead() {
        finish(running)
        assertTrue(reads.learn(emptyList(), left = setOf(running.rowId)))
        assertEquals(emptyList<AgentItem>(), open())
        assertFalse(reads.learn(emptyList(), left = setOf(running.rowId)))
        assertEquals(listOf(running), reads.turnsToCheck(AGENT, emptyList()))
        finish(running)
        assertEquals(listOf(running), open())
        assertFalse(reads.learn(emptyList(), left = setOf(running.rowId)))
        assertEquals("the read found it after it had left", listOf(running), open())
    }

    /** A read that could not look into another session still keeps a turn it found after the row had left. */
    @Test
    fun aPartlyFailedReadKeepsATurnItFoundAfterItHadLeft() {
        val serial = finish(running).serial
        val read = AgentSelectorRead(null, running, 0uL, serial = serial, unread = setOf("other"))

        fun partial(began: Long) = read.copy(began = began)
        reads.learn(emptyList(), left = setOf(running.rowId))
        reads.finish(AGENT, partial(reads.begin()))
        assertEquals(listOf(running), open())

        reads.learn(listOf(running))
        val began = reads.begin()
        reads.learn(emptyList(), left = setOf(running.rowId))
        reads.finish(AGENT, partial(began))
        assertEquals("it left while the read ran", emptyList<AgentItem>(), open())
    }

    /** An open turn no read has told about asks for one read. The turn's next version can ask again. */
    @Test
    fun anUnreadOpenTurnAsksForOneRead() {
        finish(ended)
        val elsewhere = turn("b", AgentItemState.Running).copy(session = "other")
        assertTrue(reads.learn(listOf(elsewhere)))
        assertFalse(reads.learn(listOf(elsewhere)))
        assertTrue(reads.learn(listOf(elsewhere.copy(version = 2))))
        assertFalse("a known one asks for none", reads.learn(listOf(ended)))

        val checked = AgentSelectorRead(null, ended, 0uL, checked = mapOf("b" to 3L), serial = reads.begin())
        reads.finish(AGENT, checked)
        assertFalse(reads.learn(listOf(elsewhere.copy(version = 3))))
        assertTrue(reads.learn(listOf(elsewhere.copy(version = 4))))
    }

    /** A deadline that a page told without the turn counts for its copy from a read and for one met later. */
    @Test
    fun aDeadlineCountsWhereverItsTurnIsMet() {
        fun working() = mergeAgentTurns(emptyList(), reads.latest, reads.met, nowSeconds = 5uL)
        finish(running)
        assertEquals(listOf(running), working())
        reads.learn(emptyList(), expiring = mapOf(running.rowId to 5uL))
        assertEquals("read", emptyList<AgentItem>(), working())

        val next = turn("b", AgentItemState.Running)
        reads.learn(emptyList(), expiring = mapOf(next.rowId to 5uL))
        reads.learn(listOf(next))
        assertEquals("met later", emptyList<AgentItem>(), working())
        val later = turn("c", AgentItemState.Running)
        reads.learn(listOf(later))
        assertEquals("without a deadline", listOf(later), working())
    }

    /** So does one that the page told while the read that found the turn was still under way. */
    @Test
    fun aDeadlineToldDuringAReadCounts() {
        val read = AgentSelectorRead(null, running, 0uL, serial = reads.begin())
        reads.learn(emptyList(), expiring = mapOf(running.rowId to 5uL))
        reads.finish(AGENT, read)
        assertEquals(emptyList<AgentItem>(), mergeAgentTurns(emptyList(), reads.latest, nowSeconds = 5uL))
        assertEquals(listOf(5uL), reads.latest.getValue(AGENT).deadlines)
    }

    /** Rows missing from the middle of a page have left the chat, those missing at an end only when it ends there. */
    @Test
    fun onlyRowsThatCannotHaveBeenPushedOffAreRemoved() {
        val rows = AgentHistoryRows()
        val turns = (1..4).map { rows.turn("t$it", "s", it) }
        val before = page(turns)

        fun removed(
            now: TimelinePageFfi,
            was: TimelinePageFfi? = before,
        ) = turns.filter { it.messageIdHex in now.turnsRemovedSince(was) }
        assertEquals(emptyList<TimelineMessageRecordFfi>(), removed(page(turns), was = null))
        assertEquals(listOf(turns[1]), removed(page(turns - turns[1], more = true)))
        assertEquals(emptyList<TimelineMessageRecordFfi>(), removed(page(turns.drop(1), more = true)))
        assertEquals(listOf(turns[0]), removed(page(turns.drop(1))))
        assertEquals(listOf(turns[3]), removed(page(turns.dropLast(1))))
        assertEquals(turns, removed(page(emptyList())))
        assertEquals(emptyList<TimelineMessageRecordFfi>(), removed(page(rows.messages(2, from = 9), more = true)))
        val message = rows.messages(1, from = 2)
        val withMessage = page(turns.take(1) + message + turns.drop(1))
        assertEquals("a message is no turn", emptySet<String>(), before.turnsRemovedSince(withMessage))
    }

    /** A turn that left the chat or no longer counts is gone, but an expired one still came after others. */
    @Test
    fun anExpiredTurnIsNotGone() {
        val rows = AgentHistoryRows()
        val lasting = rows.turn("t1", "s", 1)
        val expiry = lasting.timelineAt + 60uL
        val expiring = rows.turn("t2", "s", 2).copy(retentionExpiresAt = expiry)
        val first = page(listOf(lasting, expiring))
        val shown = AgentTurnRemovals().next(null, first)
        val left = shown.next(first, page(listOf(lasting)))

        val due = expiry.toLong() * 1_000L
        val row = setOf(expiring.messageIdHex)
        assertEquals("shown", emptySet<String>(), shown.gone(emptySet(), due - 1L))
        assertEquals("unusable", row, shown.gone(row, due - 1L))
        assertEquals("left", row, left.gone(emptySet(), due - 1L))
        assertEquals("expired", emptySet<String>(), left.gone(row, due))
    }

    /** Publishes a new read of [turn] alone and returns it. */
    private fun finish(turn: AgentItem): AgentSelectorRead {
        val read = AgentSelectorRead(null, turn, 0uL, serial = reads.begin())
        reads.finish(AGENT, read)
        return read
    }

    /** The turns Stop can mean from the reads alone. */
    private fun open() = mergeAgentTurns(emptyList(), reads.latest)

    private fun page(
        rows: List<TimelineMessageRecordFfi>,
        more: Boolean = false,
    ) = TimelinePageFfi(rows, hasMoreBefore = more, hasMoreAfter = false)

    private fun turn(
        rowId: String,
        state: AgentItemState,
    ) = AgentItem(
        rowId = rowId,
        agentPubkeyHex = AGENT,
        version = 1,
        state = state,
        title = "",
        text = "",
        itemId = rowId,
        session = "s",
        turn = rowId,
        body = AgentItemBody.Turn(durationMs = null),
    )

    private companion object {
        const val AGENT = "c0de"
    }
}
