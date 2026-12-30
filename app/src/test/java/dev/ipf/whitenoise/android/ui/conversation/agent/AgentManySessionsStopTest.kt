package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Which turn Stop interrupts when an agent has several sessions, or when its reads and the activity page disagree. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class AgentManySessionsStopTest : AgentStopRoutesCase() {
    private val shownTurn = claude.turn("n1", "new", 8)
    private val otherTurn = claude.turn("o1", "old", 9)

    /** The read found two sessions without a turn. Both start their first while reads fail, the shown one earlier. */
    @Test
    fun detailsStopTheShownSessionsFirstTurn() {
        openWithoutTurns()
        composeRule.runOnIdle { activity.show(claude.sender) }
        settle()
        assertEquals(0, stops(claude))
        startBothWhileReadsFail()
        await { stops(claude) == 1 }
        settle()
        stopInDetails()
        assertStopped(shownTurn)
    }

    /** The agent menu stops the same one of those two. */
    @Test
    fun theMenuStopsTheShownSessionsFirstTurn() {
        openWithoutTurns()
        startBothWhileReadsFail()
        settle()
        stopInMenu()
        assertStopped(shownTurn)
    }

    /**
     * Every read succeeds. The shown session's turn began later than another session's and has ended, and details stop
     * the one still running.
     */
    @Test
    fun detailsStopAnotherSessionsTurnOnceTheShownOnesLaterTurnEnded() {
        val earlier = openWithAnEarlierTurnRunning()
        composeRule.runOnIdle { activity.show(claude.sender) }
        await { stops(claude) == 1 }
        settle()
        stopInDetails()
        assertStopped(earlier)
    }

    /** So does the agent menu. */
    @Test
    fun theMenuStopsAnotherSessionsTurnOnceTheShownOnesLaterTurnEnded() {
        val earlier = openWithAnEarlierTurnRunning()
        settle()
        stopInMenu()
        assertStopped(earlier)
    }

    /** The menu does too when that turn was never loaded and only the activity page of the details showed it. */
    @Test
    fun aTurnMetOnThePageKeepsItsStopInTheMenu() {
        val earlier = openWithAnEarlierTurnRunning(loaded = false)
        settle()
        assertEquals(emptyList<String>(), working.map { it.rowId })
        composeRule.runOnIdle { activity.show(claude.sender) }
        await { stops(claude) == 1 && working.any { it.rowId == earlier.messageIdHex } }
        closeDetails()
        settle()
        stopInMenu()
        assertStopped(earlier)
    }

    /** Another session's open turn that a read found not running, as its session was closed, takes no Stop. */
    @Test
    fun aTurnOfAClosedSessionIsNotStopped() {
        val left = claude.turn("o1", "old", 3)
        val ended = claude.turn("n1", "new", 8).finished()
        native.records = listOf(claude.session("old", 0).finished(), left, claude.session("new", 5), ended)
        openOnTurn(ended)
        composeRule.runOnIdle { activity.show(claude.sender) }
        settle()
        assertEquals(0, stops(claude))
        assertEquals(emptyList<String>(), working.map { it.rowId })
    }

    /** A running turn that only the page knows keeps its Stop when newer messages push it off, not when it is gone. */
    @Test
    fun aTurnRemovedFromThePageLosesItsStop() {
        openCodexFromThePage()
        composeRule.runOnIdle { pushOffPage(codexTurn) }
        settle()
        assertEquals(1, stops(codex))
        composeRule.runOnIdle { showWholePage() }
        settle()
        assertEquals(1, stops(codex))
        composeRule.runOnIdle { takeFromChat(codexTurn) }
        await { stops(codex) == 0 }
    }

    /** It loses its Stop as well when the row stays and no longer counts. */
    @Test
    fun aTurnInvalidatedOnThePageLosesItsStop() {
        openCodexFromThePage()
        composeRule.runOnIdle { putOnPage(codexTurn.copy(invalidationStatus = "LosingBranch")) }
        await { stops(codex) == 0 }
        settle()
        assertEquals(0, stops(codex))
    }

    /** A turn the last read found running has no Stop once the page shows it gone, while the next read fails. */
    @Test
    fun aReadTurnRemovedFromThePageLosesItsStop() {
        openDetails(codex.sender)
        composeRule.runOnIdle { load(native.records - codexTurn) }
        settle()
        assertEquals(1, stops(codex))
        native.failingSenders += codex.sender
        composeRule.runOnIdle { takeFromChat(codexTurn) }
        await { stops(codex) == 0 }
        closeDetails()
        settle()
        assertEquals(listOf(claudeTurn.messageIdHex), working.map { it.rowId })
    }

    /**
     * A read has found Codex's session and still looks for its turn when the page shows that the turn ended. The read
     * then fails, after the details have closed, and does not bring the Stop back.
     */
    @Test
    fun aLateFailedReadDoesNotBringBackAnEndedTurn() {
        openDetails(codex.sender)
        composeRule.runOnIdle { load(native.records - codexTurn) }
        settle()
        assertEquals(1, stops(codex))
        val looking = CountDownLatch(1)
        val release = CountDownLatch(1)
        native.failingWhen = {
            val query = native.queries.last()
            val turn = query.sender == codex.sender && query.since == codexTurn.timelineAt
            if (turn) {
                looking.countDown()
                assertTrue(release.await(HOLD_SECONDS, TimeUnit.SECONDS))
            }
            turn
        }
        composeRule.runOnIdle { activity.sessions?.refresh() }
        await { looking.count == 0L }
        val before = native.failures

        composeRule.runOnIdle { putOnPage(codex.turn("x1", "x", 4, version = 2).finished()) }
        await { stops(codex) == 0 }
        closeDetails()
        release.countDown()
        await { native.failures > before }
        settle()
        assertEquals(listOf(claudeTurn.messageIdHex), working.map { it.rowId })
    }

    /** Opens a chat once Claude was read with two sessions, "new" the shown one, that have no turn yet. */
    private fun openWithoutTurns() {
        native.records = listOf(claude.session("old", 0), claude.session("new", 1))
        open()
        await {
            activity.sessions
                ?.read(claude.sender)
                ?.shownSession == "new"
        }
        settle()
    }

    /** Claude's reads fail from now on, and each of its sessions starts a turn, loaded and on the page. */
    private fun startBothWhileReadsFail() {
        native.failingSenders += claude.sender
        composeRule.runOnIdle {
            putOnPage(shownTurn)
            putOnPage(otherTurn)
            load(native.records)
        }
    }

    /** Opens a chat where the shown session's turn ended after another session's began, and gives that running one. */
    private fun openWithAnEarlierTurnRunning(loaded: Boolean = true): TimelineMessageRecordFfi {
        val earlier = claude.turn("o1", "old", 3)
        val ended = claude.turn("n1", "new", 8).finished()
        native.records = listOf(claude.session("old", 0), earlier, claude.session("new", 5), ended)
        openOnTurn(ended, native.records.filter { loaded || it != earlier })
        return earlier
    }

    /** Opens the chat with [rows] loaded, once Claude was read with [turn] as the one to show. */
    private fun openOnTurn(
        turn: TimelineMessageRecordFfi,
        rows: List<TimelineMessageRecordFfi> = native.records,
    ) {
        open(loaded = rows)
        await {
            activity.sessions
                ?.read(claude.sender)
                ?.turn
                ?.rowId == turn.messageIdHex
        }
    }

    /** Opens Codex's page while only the activity page holds its turn, since its reads fail. */
    private fun openCodexFromThePage() {
        native.failingSenders += codex.sender
        open(loaded = native.records.filter { it.sender == claude.sender })
        await { activity.sessions?.read(claude.sender) != null }
        composeRule.runOnIdle { activity.show(codex.sender) }
        await { stops(codex) == 1 }
    }

    /** Presses Claude's Stop in its details, once the agent answers reads again. */
    private fun stopInDetails() {
        native.failingSenders -= claude.sender
        detailsStop(claude).assertIsEnabled().performClick()
    }

    /** Presses Claude's Stop in the composer's agent menu, once the agent answers reads again. */
    private fun stopInMenu() {
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        await { composeRule.onAllNodesWithContentDescription(stopText(claude)).fetchSemanticsNodes().isNotEmpty() }
        native.failingSenders -= claude.sender
        menuStop(claude.sender).assertIsEnabled().performClick()
    }

    private fun closeDetails() {
        composeRule.onNodeWithContentDescription("Close").performClick()
        await { composeRule.onAllNodesWithContentDescription("Close").fetchSemanticsNodes().isEmpty() }
    }

    private companion object {
        const val HOLD_SECONDS = 15L
    }
}
