package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch

/** Whether an agent reads as working, in each place that says so, follows the turn that its Stop means. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class AgentWorkingStatusTest : AgentStopRoutesCase() {
    private val left = claude.turn("n0", "new", 8)
    private val other = claude.turn("o1", "old", 9)
    private val sessions = listOf(claude.session("old", 0), claude.session("new", 1))

    /** The end of a session's later turn ends its work, although the row of the earlier one was left open. */
    @Test
    fun aTurnLeftOpenIsNoWorkOnceALaterOneEnded() = assertIdleAfter(claude.turn("n1", "new", 9).finished())

    /** The details opened from the earlier turn's line agree, also once MDK no longer has the later one. */
    @Test
    fun aTurnLeftOpenShowsItsEndOnceTheLaterOneThatEndedIsPruned() {
        val later = claude.turn("n1", "new", 9).finished()
        native.records = sessions + left + later
        open(loaded = sessions + left)
        await { readTurns() == listOf("n1") }
        composeRule.onNodeWithTag(left.messageIdHex).performClick()
        await { composeRule.onAllNodesWithText("Ended", substring = true).fetchSemanticsNodes().isNotEmpty() }
        prune(later)
        composeRule.onNodeWithText("Ended", substring = true).assertExists()
        assertEquals(0, stops(claude))
    }

    /** So does a later turn that has expired and is not loaded. */
    @Test
    fun aTurnLeftOpenIsNoWorkOnceALaterOneExpired() {
        assertIdleAfter(claude.turn("n1", "new", 9).copy(retentionExpiresAt = 5uL))
    }

    /** The rows in MDK alone tell as much. */
    @Test
    fun aTurnThatWasNeverLoadedIsNoWorkOnceALaterOneEnded() {
        val later = claude.turn("n1", "new", 9).finished()
        native.offPage = setOf(left.messageIdHex, later.messageIdHex)
        assertIdleAfter(later, loaded = sessions)
    }

    /** So does the end of its session, also once MDK no longer has the session's row and takes the turn for running. */
    @Test
    fun aTurnLeftOpenInAClosedSessionIsNoWorkOnceThatSessionExpired() {
        val closed = sessions.last().finished()
        native.records = listOf(sessions.first(), closed, left)
        open()
        await { activity.sessions?.read(claude.sender) != null }
        settle()
        assertEquals(emptyList<String>(), working.map { it.rowId })

        prune(closed)
        assertEquals(emptyList<String>(), working.map { it.rowId })
        assertFalse(buttonShowsWork())
        composeRule.runOnIdle { activity.show(claude.sender) }
        settle()
        assertEquals(0, stops(claude))
    }

    /** The rows in MDK alone tell that too. */
    @Test
    fun aTurnThatWasNeverLoadedIsNoWorkOnceItsClosedSessionExpired() {
        val closed = sessions.last().finished()
        native.records = listOf(sessions.first(), closed, left)
        native.offPage = setOf(closed.messageIdHex, left.messageIdHex)
        open(loaded = listOf(sessions.first()))
        await { activity.sessions?.read(claude.sender) != null }
        settle()
        prune(closed)
        assertEquals(emptyList<String>(), working.map { it.rowId })
        assertFalse(buttonShowsWork())
        composeRule.runOnIdle { activity.show(claude.sender) }
        settle()
        assertEquals(0, composeRule.onAllNodesWithText("Working", substring = true).fetchSemanticsNodes().size)
        assertEquals(0, stops(claude))
    }

    /** The composer and the loading sheet list the agents in this order. */
    @Test
    fun theAgentWhoseTurnBeganLastComesFirst() {
        native.records = sessions + codex.session("x", 2) + left + codex.turn("x1", "x", 9)
        open()
        await { working.size == 2 }
        assertEquals(listOf("x1", "n0"), working.map { it.turn })
    }

    /** An agent at work in a session other than the one shown reads as working to a viewer who cannot stop it. */
    @Test
    fun workInAnotherSessionShowsWithoutSendRights() {
        native.records = sessions + other
        openReadOnly()
        await { activity.sessions?.read(claude.sender) != null }
        settle()
        assertTrue(buttonShowsWork())
        composeRule.runOnIdle { activity.show(claude.sender) }
        settle()
        composeRule.onNodeWithText("Working").assertExists()
        assertEquals(0, stops(claude))
    }

    /** The details say so too while they load. */
    @Test
    fun workShowsWithoutSendRightsWhileTheDetailsLoad() {
        native.records = sessions + codex.session("x", 2) + other
        native.failingSenders += codex.sender
        openReadOnly()
        composeRule.runOnIdle { activity.show(claude.sender) }
        settle()
        composeRule.onNodeWithTag(AGENT_OVERVIEWS_LOADING_TAG).assertExists()
        composeRule.onNodeWithText("Working").assertExists()
        assertEquals(0, stops(claude))
    }

    /**
     * A turn can expire after its read took it for running and before anything waits for its deadline. The turn of
     * another session, which that read did not look for, is found all the same, with one more read. The first read
     * finds the expired turn alone, which proves that it chose while that turn ran: a later choice looks behind it.
     */
    @Test
    fun aTurnThatExpiresDuringItsReadUncoversAnotherSessions() {
        native.records = listOf(sessions.first(), other.copy(timelineAt = 0uL), sessions.last(), left)
        native.offPage = setOf(other.messageIdHex, left.messageIdHex)
        open(loaded = sessions)
        await { working.map { it.turn } == listOf("n0") }
        settle()

        val expiry = System.currentTimeMillis() / 1_000 + EXPIRY_SECONDS
        val read = CountDownLatch(1)
        native.heldSenders[claude.sender] = read
        val before = native.queries.size
        composeRule.runOnIdle { native.put(claude.turn("n1", "new", 9).copy(retentionExpiresAt = expiry.toULong())) }
        await { native.queries.drop(before).any { it.sender == claude.sender } }
        // The read ends while the turn runs, and nothing takes its result until the turn has expired.
        read.countDown()
        waitPast(expiry)
        val another = CountDownLatch(1)
        native.heldSenders[claude.sender] = another
        await { readTurns() == listOf("n1") }
        assertEquals(emptyList<String>(), working.map { it.rowId })
        another.countDown()
        await { working.map { it.rowId } == listOf(other.messageIdHex) }
        settle()
        val queries = native.queries.size
        settle()
        assertEquals("no read follows another", queries, native.queries.size)
    }

    /** The turns that Claude's latest read found, by name. */
    private fun readTurns(): List<String?> {
        val read = activity.sessions?.read(claude.sender)
        return read?.turns.orEmpty().map { it.turn }
    }

    /** Has MDK drop [row], as it does once that has expired, and lets the read that follows succeed. */
    private fun prune(row: TimelineMessageRecordFfi) {
        composeRule.runOnIdle { putOnPage(row.copy(retentionExpiresAt = 5uL)) }
        settle()
        val before = native.queries.size
        composeRule.runOnIdle { takeFromChat(row) }
        await { native.queries.size > before }
        settle()
    }

    /**
     * Claude, whose session has [later] after the turn left open, is idle in its menu, button and details, and stays so
     * once MDK no longer has [later]. The chat has [loaded] these of the rows.
     */
    private fun assertIdleAfter(
        later: TimelineMessageRecordFfi,
        loaded: List<TimelineMessageRecordFfi> = sessions + left,
    ) {
        native.records = sessions + left + later
        open(loaded = loaded)
        await {
            activity.sessions
                ?.read(claude.sender)
                ?.turn
                ?.turn == "n1"
        }
        settle()
        assertEquals(emptyList<String>(), working.map { it.rowId })
        assertFalse(buttonShowsWork())
        composeRule.runOnIdle { activity.show(claude.sender) }
        await { composeRule.onAllNodesWithText("Idle").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, stops(claude))

        prune(later)
        assertEquals(emptyList<String>(), working.map { it.rowId })
        assertFalse(buttonShowsWork())
        composeRule.onNodeWithText("Idle").assertExists()
        assertEquals(0, stops(claude))
    }

    /** Opens the chat, without the running turn's row, for a viewer who has yet to accept it and so cannot send. */
    private fun openReadOnly() {
        open(loaded = native.records - other)
        composeRule.runOnIdle { controller.group = controller.group.copy(pendingConfirmation = true) }
    }

    /** Whether the composer's agent button says that an agent works. */
    private fun buttonShowsWork(): Boolean {
        val described = composeRule.onAllNodesWithContentDescription(", working", substring = true)
        return described.fetchSemanticsNodes().isNotEmpty()
    }

    private companion object {
        const val EXPIRY_SECONDS = 6L
    }
}
