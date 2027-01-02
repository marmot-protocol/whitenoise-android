package dev.ipf.whitenoise.android.ui.conversation.agent

import android.os.SystemClock
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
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
        recoverReads(codex)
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
        recoverReads(codex)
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
        recoverReads(codex)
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
        recoverReads(codex)
        detailsStop(codex).assertIsEnabled().performClick()
        assertStopped(next)
    }

    /**
     * Claude works in two sessions, and the one not shown started its turn later, which the page alone holds. Agent
     * details stop the turn of the session they show.
     */
    @Test
    fun aLaterTurnOfAnotherSessionOnThePageLeavesDetailsStopAlone() {
        val other = openOnTwoSessions()
        composeRule.runOnIdle { activity.show(claude.sender) }
        await { stops(claude) == 1 }
        composeRule.runOnIdle { putOnPage(other) }
        settle()
        detailsStop(claude).assertIsEnabled().performClick()
        assertStopped(claudeTurn)
    }

    /** Details never say "Idle" beside a Stop, here for a turn that still runs in a session before the shown one. */
    @Test
    fun aTurnOfAnEarlierSessionReadsAsWorkingBesideItsStop() {
        val elsewhere = claude.turn("o1", "old", 3)
        native.records = listOf(claude.session("old", 0), elsewhere, claude.session("new", 5))
        open()
        await {
            activity.sessions
                ?.read(claude.sender)
                ?.turn
                ?.rowId == elsewhere.messageIdHex
        }
        composeRule.runOnIdle { activity.show(claude.sender) }
        await { stops(claude) == 1 }
        composeRule.onNodeWithText("Idle").assertDoesNotExist()
    }

    /** The agent menu stops that same turn. */
    @Test
    fun aLaterTurnOfAnotherSessionLeavesTheMenusStopAlone() {
        val other = openOnTwoSessions()
        composeRule.runOnIdle { putOnPage(other) }
        settle()
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        await { composeRule.onAllNodesWithContentDescription(stopText(claude)).fetchSemanticsNodes().isNotEmpty() }
        menuStop(claude.sender).assertIsEnabled().performClick()
        assertStopped(claudeTurn)
    }

    /** So does either one while a new row in the chat makes the agents' reads older than the loaded rows. */
    @Test
    fun aLaterLoadedTurnOfAnotherSessionLeavesStopAloneWhileReadsFail() {
        val other = openOnTwoSessions()
        composeRule.runOnIdle { activity.show(claude.sender) }
        await { stops(claude) == 1 }
        native.failingSenders += claude.sender
        composeRule.runOnIdle { show(native.records + other) }
        settle()
        native.failingSenders -= claude.sender
        detailsStop(claude).assertIsEnabled().performClick()
        assertStopped(claudeTurn)
    }

    /**
     * Codex's reads fail and its next turn reaches the page alone. Stop goes to that turn and leaves with it, since the
     * turn that was read is no longer the session's latest.
     */
    @Test
    fun aReplacedTurnKeepsNoStopOnceItsSuccessorEndsOnThePage() {
        openDetails(codex.sender)
        native.failingSenders += codex.sender
        val next = codex.turn("x3", "x", 9)
        composeRule.runOnIdle { putOnPage(next) }
        settle()
        assertEquals(1, stops(codex))
        composeRule.runOnIdle { putOnPage(codex.turn("x3", "x", 9, version = 2).finished()) }
        await { stops(codex) == 0 }
        settle()
        assertEquals(0, stops(codex))
    }

    /**
     * Agent details show an idle session while the last read is of a turn that ended in an earlier one. Both start a
     * turn while reads fail, the shown one first, and Stop goes to the shown session's.
     */
    @Test
    fun theShownSessionsNewTurnIsStoppedAlthoughAnotherStartsLater() {
        openAfterAnotherSessionsTurn()
        composeRule.runOnIdle { activity.show(claude.sender) }
        settle()
        assertEquals(0, stops(claude))

        native.failingSenders += claude.sender
        val shown = claude.turn("n1", "new", 8)
        composeRule.runOnIdle {
            putOnPage(shown)
            putOnPage(claude.turn("o2", "old", 9))
        }
        await { stops(claude) == 1 }
        settle()
        native.failingSenders -= claude.sender
        detailsStop(claude).assertIsEnabled().performClick()
        assertStopped(shown)
    }

    /** The agent menu does the same when both turns are in the loaded messages. */
    @Test
    fun theMenuStopsTheShownSessionsNewTurnAlthoughAnotherStartsLater() {
        openAfterAnotherSessionsTurn()
        native.failingSenders += claude.sender
        val shown = claude.turn("n1", "new", 8)
        composeRule.runOnIdle { show(native.records + shown + claude.turn("o2", "old", 9)) }
        settle()
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        await { composeRule.onAllNodesWithContentDescription(stopText(claude)).fetchSemanticsNodes().isNotEmpty() }
        native.failingSenders -= claude.sender
        menuStop(claude.sender).assertIsEnabled().performClick()
        assertStopped(shown)
    }

    /**
     * While reads fail, another session starts a turn, and then the shown one starts and ends one. Stop goes to the
     * turn that still runs.
     */
    @Test
    fun anEndedTurnLeavesStopToTheOneRunningInAnotherSession() {
        val other = openOnTwoSessions()
        composeRule.runOnIdle { activity.show(claude.sender) }
        await { stops(claude) == 1 }
        native.failingSenders += claude.sender
        composeRule.runOnIdle {
            putOnPage(other)
            putOnPage(claude.turn("c2", "c", 10).finished())
        }
        settle()
        native.failingSenders -= claude.sender
        detailsStop(claude).assertIsEnabled().performClick()
        assertStopped(other)
    }

    /**
     * The end of Codex's turn reaches the page alone while its reads fail. Its Stop stays away once newer messages push
     * the row off the page, and in the composer after the details close.
     */
    @Test
    fun aTurnSeenToEndStaysEndedOnceItsRowLeavesThePage() {
        openDetails(codex.sender)
        composeRule.runOnIdle { load(native.records - codexTurn) }
        settle()
        native.failingSenders += codex.sender
        composeRule.runOnIdle { putOnPage(codex.turn("x1", "x", 4, version = 2).finished()) }
        await { stops(codex) == 0 }
        composeRule.runOnIdle { pushOffPage(codexTurn) }
        settle()
        assertEquals(0, stops(codex))
        assertEquals(listOf(claudeTurn.messageIdHex), working.map { it.rowId })

        closeDetailsAndOpenMenu()
        menuStop(claude.sender).assertExists()
        menuStop(codex.sender).assertDoesNotExist()
    }

    /**
     * An ended turn of the same moment is loaded in the chat, and the running one is on the page alone. The ended one's
     * row ID sorts later, but MDK has the running one last, so the agent menu still stops it.
     */
    @Test
    fun anEndedTurnOfTheSameMomentHidesNoRunningOneInTheMenu() {
        openDetails(codex.sender)
        val ended = codex.turn("x9", "x", 4).finished()
        composeRule.runOnIdle { loadUpTo(ended, later = codexTurn) }
        await {
            activity.sessions
                ?.read(codex.sender)
                ?.checked
                ?.containsKey(ended.messageIdHex) == true
        }
        settle()
        assertEquals(1, stops(codex))

        closeDetailsAndOpenMenu()
        menuStop(codex.sender).performClick()
        assertStopped(codexTurn)
    }

    /**
     * The page learns of a turn's deadline, in the same version, only once it has passed, and leaves the row out. The
     * details opened from the turn's line, the menu and the button take the turn it had shown before for expired too.
     */
    @Test
    fun aTurnWhoseDeadlineArrivesOnceItHasPassedLosesItsStop() {
        native.failingSenders += claude.sender
        open()
        composeRule.onNodeWithTag(claudeTurn.messageIdHex).performClick()
        await { stops(claude) == 1 }
        composeRule.runOnIdle { load(native.records - claudeTurn) }
        settle()
        assertEquals(1, stops(claude))

        val passed = System.currentTimeMillis() / 1_000 - 1
        composeRule.runOnIdle { putOnPage(claudeTurn.copy(retentionExpiresAt = passed.toULong())) }
        await { stops(claude) == 0 }
        composeRule.onNodeWithText("Ended", substring = true).assertExists()
        assertEquals(listOf(codexTurn.messageIdHex), working.map { it.rowId })
    }

    private fun closeDetailsAndOpenMenu() {
        composeRule.onNodeWithContentDescription("Close").performClick()
        await { stops(claude) == 0 }
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        await { stops(claude) == 1 }
    }

    /**
     * Claude's turn, whose details are open, expires while its reads fail. The page tells its deadline only once that
     * has passed, and never showed the turn itself.
     */
    @Test
    fun aTurnWhoseDeadlineThePageTellsTooLateLosesItsStop() {
        native.failingSenders += claude.sender
        native.offPage = setOf(claudeTurn.messageIdHex)
        open()
        composeRule.onNodeWithTag(claudeTurn.messageIdHex).performClick()
        await { stops(claude) == 1 }
        settle()

        composeRule.runOnIdle {
            load(native.records - claudeTurn)
            native.records = native.records.map { if (it == claudeTurn) it.copy(retentionExpiresAt = 5uL) else it }
            showWholePage()
        }
        await { stops(claude) == 0 }
        settle()
        assertEquals(0, stops(claude))
    }

    @Test
    fun anExpiredTurnDisappearsFromAnUnchangedActivityPage() {
        val expiry = System.currentTimeMillis() / 1_000 + 8
        val replacement = claude.turn("c2", "c", 5).finished().copy(retentionExpiresAt = expiry.toULong())
        native.records += replacement
        open(loaded = native.records - replacement)
        composeRule.runOnIdle { activity.show(claude.sender) }
        composeRule.onNodeWithText("Activity").performClick()
        val finished = composeRule.onAllNodesWithText("Finished", substring = true)
        await { finished.fetchSemanticsNodes().isNotEmpty() }

        waitPast(expiry)
        await { finished.fetchSemanticsNodes().isEmpty() }
        assertTrue(replacement in native.records)
    }

    /** Opens a chat where Claude has an older second session, and gives a later turn of that one, not yet sent. */
    private fun openOnTwoSessions(): TimelineMessageRecordFfi {
        native.records = listOf(claude.session("old", 0)) + native.records
        open()
        await {
            activity.sessions
                ?.read(claude.sender)
                ?.turn
                ?.rowId == claudeTurn.messageIdHex
        }
        return claude.turn("o1", "old", 9)
    }

    /** Opens the chat once the agent was read: it shows one session, and its last turn ended in another. */
    private fun openAfterAnotherSessionsTurn() {
        val ended = claude.turn("o1", "old", 3).finished()
        native.records = listOf(claude.session("old", 0), claude.session("new", 1), ended)
        open()
        await {
            activity.sessions
                ?.read(claude.sender)
                ?.turn
                ?.rowId == ended.messageIdHex
        }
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
        open(loaded = native.records.filter { it.sender == claude.sender })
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
