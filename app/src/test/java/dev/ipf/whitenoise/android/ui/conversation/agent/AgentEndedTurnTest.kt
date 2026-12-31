package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.ui.test.onAllNodesWithText
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.sendAgentRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A turn left open is over once a later one took its place or its session closed, wherever the chat learned of that and
 * whatever became of the rows since: nothing shows it as work, and a Stop for it does not leave.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class AgentEndedTurnTest : AgentStopRoutesCase() {
    private val left = claude.turn("n0", "new", 8)
    private val later = claude.turn("n1", "new", 9).finished()
    private val sessions = listOf(claude.session("old", 0), claude.session("new", 1))
    private val running = claude.turn("n1", "new", 902)

    /** The later turn ran when the chat read it and then expired. Nothing had met the one before it until then. */
    @Test
    fun aTurnFirstReadOnceItsSuccessorExpiredIsOver() {
        openBeforeTheEarlierTurn()
        change { takeFromChat(running) }
        assertOver(left)
    }

    /** So is one whose successor only the chat's messages showed, since every read failed until it had expired. */
    @Test
    fun aTurnFirstReadOnceALoadedSuccessorExpiredIsOver() {
        native.records = sessions + left + running
        native.offPage = setOf(left.messageIdHex)
        native.failingSenders += claude.sender
        open(loaded = sessions + running)
        await { working.map { it.rowId } == listOf(running.messageIdHex) }
        composeRule.runOnIdle {
            takeFromChat(running)
            load(sessions)
        }
        settle()
        native.failingSenders -= claude.sender
        change { native.put(claude.messages(1, from = 950).single()) }
        assertOver(left)
    }

    /** A Stop was refused for a later turn that no surface had heard of. Its expiry admits no other Stop. */
    @Test
    fun aReplacementThatOnlyAStopMetStillCounts() {
        native.records = sessions + left
        openAndRead(loaded = native.records)
        native.records += later
        sendStop(left)
        assertStopped()
        native.records -= later
        sendStop(left)
        assertStopped()
    }

    /** The turn that took its place expired. A third one that started then and was deleted does not bring it back. */
    @Test
    fun aDeletedTurnDoesNotUndoAnEarlierReplacement() {
        native.records = sessions + left + later
        openAndRead(loaded = sessions + left)
        change { takeFromChat(later) }
        val third = claude.turn("n2", "new", 10)
        composeRule.runOnIdle { native.put(third) }
        await { working.map { it.rowId } == listOf(third.messageIdHex) }
        settle()
        change { native.put(third.copy(deleted = true)) }
        assertOver(left)
    }

    /** A turn on an older page of the activity log is over by the later one on the latest page, while reads fail. */
    @Test
    fun aTurnOnAnOlderPageHasNoStopOnceTheLatestPageShowsALaterOne() {
        assertOverFromTheLog(offLatestPage = setOf(left.messageIdHex))
    }

    /** So is one whose successor is on an older page too, when the turn itself is opened from the chat. */
    @Test
    fun aLoadedTurnHasNoStopOnceAnOlderPageShowsALaterOne() {
        assertOverFromTheLog(offLatestPage = setOf(left.messageIdHex, later.messageIdHex), loaded = sessions + left)
    }

    /**
     * The turn's deadline passes while a Stop asks MDK whether the deleted turn that took its place is still stored. It
     * is, so the turn counts again, but it has expired by then.
     */
    @Test
    fun aTurnThatExpiresDuringTheLastLookIsNotStopped() {
        native.records = sessions + left + later.copy(deleted = true)
        openAndRead(loaded = sessions)
        val expiry = System.currentTimeMillis() / 1_000 + EXPIRY_SECONDS
        change { native.put(left.copy(retentionExpiresAt = expiry.toULong())) }
        assertEquals(listOf(left.messageIdHex), working.map { it.rowId })

        val over = controller.agentTimeline.sessionReads.over
        over.learn(left.messageIdHex, listOf(later.messageIdHex), emptySet())
        var askedAt = Long.MAX_VALUE
        native.failingWhen = { query ->
            if (query.sender == null && query.beforeMessageId == later.messageIdHex) {
                askedAt = minOf(askedAt, System.currentTimeMillis() / 1_000)
                waitPast(expiry)
            }
            false
        }
        sendStop(left)
        assertTrue("asked while the turn ran", askedAt < expiry)
        assertStopped()
    }

    /**
     * While Claude's reads fail, the activity log shows the turn left open and the later one, and the latest page all
     * but the rows [offLatestPage]. The details of the turn left open offer no Stop.
     */
    private fun assertOverFromTheLog(
        offLatestPage: Set<String>,
        loaded: List<TimelineMessageRecordFfi> = sessions,
    ) {
        native.records = sessions + left + later
        native.offPage = offLatestPage
        native.failingSenders += claude.sender
        open(loaded = loaded)
        composeRule.runOnIdle { activity.show(claude.sender) }
        await { pagesOpened == 1 }
        settle()
        native.offPage = emptySet()
        // A thread's page is the log's, limited to the thread's own rows.
        composeRule.runOnIdle { activity.showThread("thread") }
        await { pagesOpened == 2 }
        settle()

        val turn = checkNotNull(controller.agentTimeline.itemFor(left))
        composeRule.runOnIdle { activity.show(claude.sender, turn) }
        settle()
        assertEquals("the latest page did not open anew", 2, pagesOpened)
        assertEquals(emptyList<String>(), working.map { it.rowId })
        assertEquals(0, composeRule.onAllNodesWithText("Working ·", substring = true).fetchSemanticsNodes().size)
        assertEquals(0, stops(claude))
    }

    /**
     * Opens the chat with the later turn [running], whose session has sent its row again. The turn before it is far
     * behind that row, where no read looks and no page reaches.
     */
    private fun openBeforeTheEarlierTurn() {
        val recent = listOf(claude.session("new", 901), running)
        native.records = listOf(left) + claude.messages(800, from = 100) + recent
        native.offPage = setOf(left.messageIdHex)
        openAndRead(loaded = recent)
        assertEquals(listOf(running.messageIdHex), working.map { it.rowId })
        assertEquals("no read went back to it", 0, native.olderPages(claude.sender))
    }

    /** Opens the chat with [loaded] and waits for its first read, by which Claude does nothing. */
    private fun openAndRead(loaded: List<TimelineMessageRecordFfi>) {
        open(loaded = loaded)
        await { activity.sessions?.read(claude.sender) != null }
        settle()
    }

    /** Runs [action] on the chat and lets the read that follows end. */
    private fun change(action: () -> Unit) {
        val before = native.queries.size
        composeRule.runOnIdle(action)
        await { native.queries.size > before }
        settle()
    }

    /** Nothing shows [turn] as work, neither in the composer nor in the details, and a Stop for it does not leave. */
    private fun assertOver(turn: TimelineMessageRecordFfi) {
        assertEquals(emptyList<String>(), working.map { it.rowId })
        composeRule.runOnIdle { activity.show(claude.sender) }
        settle()
        assertEquals(0, stops(claude))
        sendStop(turn)
        assertStopped()
    }

    /** Sends the Stop that a surface would have offered for [turn], and waits until it was accepted or refused. */
    private fun sendStop(turn: TimelineMessageRecordFfi) {
        val item = checkNotNull(controller.agentTimeline.itemFor(turn))
        val sent =
            CoroutineScope(Dispatchers.Main).async {
                controller.sendAgentRequest(item, AgentRequest.Interrupt(words = "Stop"), "token")
            }
        await { sent.isCompleted }
    }

    private companion object {
        const val EXPIRY_SECONDS = 8L
    }
}
