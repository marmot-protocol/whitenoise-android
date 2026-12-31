package dev.ipf.whitenoise.android.ui.conversation.agent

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

    /** MDK alone has the turn and its closed session, whose row expires before the turn's. */
    @Test
    fun aTurnThatWasNeverLoadedStaysOverOnceItsClosedSessionExpired() {
        val closed = sessions.last().finished()
        native.records = listOf(sessions.first(), closed, left)
        openAndRead(loaded = listOf(sessions.first()))
        change { takeFromChat(closed) }
        assertOver(left)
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
        assertEquals(0, stops(claude))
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
