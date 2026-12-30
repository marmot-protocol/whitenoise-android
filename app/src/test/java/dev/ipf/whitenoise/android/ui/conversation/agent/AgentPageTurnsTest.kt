package dev.ipf.whitenoise.android.ui.conversation.agent

import android.os.SystemClock
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Agent details for a turn that is on the activity page but not among the chat's loaded messages. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class AgentPageTurnsTest : AgentStopRoutesCase() {
    /** Codex's session cannot be read, so the page is all that knows its turn, and still offers its Stop. */
    @Test
    fun anUnreadableAgentsTurnOnThePageCanBeStopped() {
        openCodexFromThePage()
        native.failingSenders -= codex.sender
        detailsStop(codex).assertIsEnabled().performClick()
        assertStopped(codexTurn)
    }

    /**
     * A Stop sent before a restart is found again for such a turn. It keeps the wait it had left, and a second
     * press meanwhile sends nothing.
     */
    @Test
    fun anEarlierStopOfATurnOnThePageIsRestored() {
        val history = CountDownLatch(1)
        ownRequests = {
            assertTrue(history.await(HOLD_SECONDS, TimeUnit.SECONDS))
            listOf(earlierStop())
        }
        openCodexFromThePage()
        native.failingSenders -= codex.sender
        val progress = activity.requestProgress
        assertNull(progress.nextDeadline)

        history.countDown()
        await { progress.status(codexTurn.messageIdHex) == AgentRequestStatus.AwaitingAgent }
        val left = checkNotNull(progress.nextDeadline) - SystemClock.elapsedRealtime()
        assertTrue("the wait must not start anew: $left", left <= LEFT_SECONDS * 1_000)
        await { composeRule.onAllNodesWithText("Stopping…").fetchSemanticsNodes().isNotEmpty() }
        detailsStop(codex).performClick()
        settle()
        assertStopped()
        assertEquals(AgentRequestStatus.AwaitingAgent, progress.status(codexTurn.messageIdHex))
    }

    /**
     * Codex's turn ended and was read, and then its reads fail. A turn it starts now reaches only the page, and is the
     * one to stop.
     */
    @Test
    fun aTurnThatStartsWhileReadsFailCanBeStopped() {
        native.records = native.records.map { if (it == codexTurn) it.finished() else it }
        open()
        composeRule.runOnIdle { activity.show(codex.sender) }
        await {
            activity.sessions
                ?.read(codex.sender)
                ?.turn
                ?.rowId == codexTurn.messageIdHex
        }
        settle()
        assertEquals(0, stops(codex))

        native.failingSenders += codex.sender
        val next = codex.turn("x3", "x", 9)
        composeRule.runOnIdle { putOnPage(next) }
        await { stops(codex) == 1 }
        assertEquals(
            codexTurn.messageIdHex,
            activity.sessions
                ?.read(codex.sender)
                ?.turn
                ?.rowId,
        )
        native.failingSenders -= codex.sender
        detailsStop(codex).assertIsEnabled().performClick()
        assertStopped(next)
    }

    /**
     * Codex's reads fail. Its loaded turn ended in an earlier epoch with a later clock, and the turn it works on now is
     * on the page alone.
     */
    @Test
    fun aTurnAfterTheClockWentBackCanBeStoppedWhileReadsFail() {
        val ended = codex.turn("x1", "x", 20).copy(sourceEpoch = 1uL).finished()
        val next = codex.turn("x3", "x", 9).copy(sourceEpoch = 2uL)
        native.records = native.records.map { if (it == codexTurn) ended else it }
        openWhileCodexIsUnreadable(loaded = native.records)
        assertEquals(0, stops(codex))

        composeRule.runOnIdle { putOnPage(next) }
        await { stops(codex) == 1 }
        native.failingSenders -= codex.sender
        detailsStop(codex).assertIsEnabled().performClick()
        assertStopped(next)
    }

    /** Two turns of one moment, with only the later one loaded and the ended one on the page: Stop is the later's. */
    @Test
    fun ofTwoTurnsAtOneMomentTheLaterCanBeStoppedWhileReadsFail() {
        val next = codex.turn("x3", "x", 4)
        native.records = native.records.map { if (it == codexTurn) it.finished() else it } + next
        openWhileCodexIsUnreadable(loaded = native.records.filterNot { it.messageIdHex == codexTurn.messageIdHex })
        await { stops(codex) == 1 }
        settle()
        native.failingSenders -= codex.sender
        detailsStop(codex).assertIsEnabled().performClick()
        assertStopped(next)
    }

    /** Opens Codex's page with [loaded] as the chat's loaded messages, while none of Codex's reads work. */
    private fun openWhileCodexIsUnreadable(loaded: List<TimelineMessageRecordFfi>) {
        native.failingSenders += codex.sender
        open()
        composeRule.runOnIdle { load(loaded) }
        await { activity.sessions?.read(claude.sender) != null }
        composeRule.runOnIdle { activity.show(codex.sender) }
        settle()
    }

    /** Opens Codex's page while only the activity page holds its turn. */
    private fun openCodexFromThePage() {
        native.failingSenders += codex.sender
        open()
        composeRule.runOnIdle { load(native.records.filter { it.sender == claude.sender }) }
        await { working.size == 1 && activity.sessions?.read(claude.sender) != null }
        composeRule.runOnIdle { activity.show(codex.sender) }
        await { stops(codex) == 1 }
    }

    /** The Stop this device sent for Codex's turn, with [LEFT_SECONDS] of its wait left. */
    private fun earlierStop(): AppMessageRecordFfi {
        val sent = System.currentTimeMillis() / 1_000 - WAIT_SECONDS + LEFT_SECONDS
        return AgentRecordingFixtures.load("codex_approval_allowed", events = 3).last().record.copy(
            messageIdHex = "earlier-stop",
            direction = "sent",
            kind = AgentItemReader.REQUEST_KIND,
            tags =
                listOf(
                    MessageTagFfi(listOf("p", codex.sender)),
                    MessageTagFfi(listOf("e", codexTurn.messageIdHex)),
                    MessageTagFfi(listOf("details", """{"action":"interrupt"}""")),
                ),
            recordedAt = sent.toULong(),
        )
    }

    private companion object {
        const val HOLD_SECONDS = 15L
        const val WAIT_SECONDS = 45L
        const val LEFT_SECONDS = 25L
    }
}
