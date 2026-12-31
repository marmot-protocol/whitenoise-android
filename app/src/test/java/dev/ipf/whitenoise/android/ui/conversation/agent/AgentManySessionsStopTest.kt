package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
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

    /** The menu does too when neither the loaded messages nor the activity page reach back to the running turn. */
    @Test
    fun theMenuStopsARunningTurnThatOnlyTheReadFinds() {
        val earlier = openWithAnEarlierTurnRunning(loaded = false)
        settle()
        assertEquals(listOf(earlier.messageIdHex), working.map { it.rowId })
        stopInMenu()
        assertStopped(earlier)
    }

    /** And so do the details. */
    @Test
    fun detailsStopARunningTurnThatOnlyTheReadFinds() {
        val earlier = openWithAnEarlierTurnRunning(loaded = false)
        native.offPage =
            native.records
                .take(2)
                .map { it.messageIdHex }
                .toSet()
        composeRule.runOnIdle { activity.show(claude.sender) }
        await { stops(claude) == 1 }
        settle()
        stopInDetails()
        assertStopped(earlier)
    }

    /**
     * The look for a running turn further back fails, and with it only that look. The menu stops the turn once the
     * activity page of the details showed it.
     */
    @Test
    fun aTurnMetOnThePageKeepsItsStopInTheMenu() {
        native.failingOlderPages = true
        val since = claude.messages(300, from = 10)
        native.offPage = since.map { it.messageIdHex }.toSet()
        val earlier = openWithAnEarlierTurnRunning(loaded = false, since = since)
        settle()
        assertTrue("the look further back must have failed", native.failures > 0)
        assertEquals(emptyList<String>(), working.map { it.rowId })
        composeRule.runOnIdle { activity.show(claude.sender) }
        await { stops(claude) == 1 && working.any { it.rowId == earlier.messageIdHex } }
        closeDetails()
        settle()
        native.failingOlderPages = false
        stopInMenu()
        assertStopped(earlier)
    }

    /**
     * No read has found a turn yet. The shown session's first one reaches the page alone, and another session's is
     * loaded. The menu stops the one that the details stopped, once they are closed.
     */
    @Test
    fun theMenuStopsTheTurnThatTheDetailsStopped() {
        openWithoutTurns()
        composeRule.runOnIdle { activity.show(claude.sender) }
        settle()
        startBothWhileReadsFail(loaded = { it != shownTurn })
        await { stops(claude) == 1 }
        settle()
        closeDetails()
        settle()
        stopInMenu()
        assertStopped(shownTurn)
    }

    /** The menu has a Stop as well when that is the agent's only turn. */
    @Test
    fun aFirstTurnThatOnlyThePageShowedHasItsStopInTheMenu() {
        openWithoutTurns()
        composeRule.runOnIdle { activity.show(claude.sender) }
        settle()
        native.failingSenders += claude.sender
        composeRule.runOnIdle { putOnPage(shownTurn) }
        await { stops(claude) == 1 }
        closeDetails()
        settle()
        stopInMenu()
        assertStopped(shownTurn)
    }

    /**
     * The look into another session keeps failing. The shown session's next turn, which is not among the loaded
     * messages, is found all the same and takes Stop over from the one before it.
     */
    @Test
    fun anotherSessionsFailedLookHidesNoTurnOfTheShownOne() {
        val other = claude.turn("o1", "old", 3)
        val next = claude.turn("n2", "new", 10)
        native.records = listOf(claude.session("old", 0), other, claude.session("new", 5), shownTurn)
        openOnTurn(shownTurn)
        settle()
        native.failingWhen = { it.sender == claude.sender && it.since == other.timelineAt }
        native.put(claude.turn("n1", "new", 8, version = 2).finished())
        native.put(next)
        await { working.map { it.rowId } == listOf(next.messageIdHex) }
        assertTrue("the other look must have failed", native.failures > 0)
        stopInMenu()
        assertStopped(next)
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

    /** An open turn of a closed session does not end the search for a running one further back. */
    @Test
    fun aRunningTurnBehindOneOfAClosedSessionHasItsStop() {
        val ended = claude.turn("n1", "new", 306).finished()
        showBehindClosedSession(listOf(claude.session("new", 305), ended), sessionRow = true)
        await { stops(claude) == 1 }
        assertEquals(listOf("r1"), working.map { it.turn })
    }

    /** Nor does it when it is the newest turn itself, here with a running one whose session row is missing. */
    @Test
    fun aRunningTurnBehindANewestOneOfAClosedSessionHasItsStop() {
        showBehindClosedSession(emptyList(), sessionRow = false)
        await { stops(claude) == 1 }
        assertEquals(listOf("r1"), working.map { it.turn })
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

    /** A loaded turn that stops counting, its version unchanged, loses the menu's Stop while reads fail. */
    @Test
    fun aLoadedTurnThatIsInvalidatedLosesItsStop() {
        open()
        await { activity.sessions?.read(codex.sender)?.turn != null }
        settle()
        assertEquals(setOf(claudeTurn.messageIdHex, codexTurn.messageIdHex), working.mapTo(HashSet()) { it.rowId })
        native.failingSenders += codex.sender
        val invalidated = codexTurn.copy(invalidationStatus = "LosingBranch")
        composeRule.runOnIdle { load(native.records.map { if (it == codexTurn) invalidated else it }) }
        await { working.map { it.rowId } == listOf(claudeTurn.messageIdHex) }
        settle()
        assertEquals(listOf(claudeTurn.messageIdHex), working.map { it.rowId })
    }

    /** A running turn whose row moves to before the page keeps its Stop, since a read still finds it. */
    @Test
    fun aTurnMovedBeforeThePageKeepsItsStop() {
        openDetails(codex.sender)
        composeRule.runOnIdle { load(native.records - codexTurn) }
        settle()
        composeRule.runOnIdle { moveBeforePage(codexTurn) }
        settle()
        assertEquals(1, stops(codex))
        closeDetails()
        settle()
        assertTrue(working.any { it.rowId == codexTurn.messageIdHex })
    }

    /**
     * A disappearing turn is off the page when the page fails and the person retries. Its Stop still goes once it
     * expires.
     */
    @Test
    fun aTurnThatExpiresAfterARetryLosesItsStop() {
        openCodexFromThePage()
        val expiry = System.currentTimeMillis() / 1_000 + EXPIRY_SECONDS
        composeRule.runOnIdle { putOnPage(codexTurn.copy(retentionExpiresAt = expiry.toULong())) }
        settle()
        composeRule.runOnIdle { pushOffPage(codexTurn) }
        settle()
        breakPage()
        settle()
        composeRule.onNodeWithText("Retry").performClick()
        await { pagesOpened == 2 }
        settle()
        assertEquals("an unexpired turn keeps its Stop", 1, stops(codex))

        waitPast(expiry)
        composeRule.runOnIdle { putOnPage(claude.turn("c9", "c", 9).finished()) }
        await { stops(codex) == 0 }
    }

    /** MDK can hold an expired turn for up to an hour. Its Stop goes when it expires, with nothing else happening. */
    @Test
    fun aTurnThatExpiresInAQuietChatLosesItsStop() {
        val expiry = openOnAnExpiringCodexTurn()
        composeRule.runOnIdle { activity.show(codex.sender) }
        await { stops(codex) == 1 }
        closeDetails()
        assertEquals(setOf(claudeTurn.messageIdHex, codexTurn.messageIdHex), working.mapTo(HashSet()) { it.rowId })

        waitPast(expiry)
        await { working.map { it.rowId } == listOf(claudeTurn.messageIdHex) }
        settle()
        assertEquals(listOf(claudeTurn.messageIdHex), working.map { it.rowId })
    }

    /** Its agent stops reading as working then too: on the agent button and in the menu. */
    @Test
    fun aTurnThatExpiresInAQuietChatLeavesItsAgentReady() {
        val expiry = openOnAnExpiringCodexTurn()
        composeRule.runOnIdle { load(native.records.filter { it.messageIdHex != codexTurn.messageIdHex }) }
        leave(claude)
        await { shows("${name(codex)}, working") }

        waitPast(expiry)
        await { shows("${name(codex)}, ready") }
        settle()
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        await { composeRule.onAllNodesWithText("Ready", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, stops(codex))
    }

    /** So do the details, whose activity page still lists the turn. */
    @Test
    fun aTurnThatExpiresInAQuietChatLeavesItsAgentIdleInDetails() = assertIdleInDetailsAfterExpiry()

    /** And when that page does not reach back to the turn, which only the read finds. */
    @Test
    fun aTurnThatExpiresBehindThePageLeavesItsAgentIdleInDetails() {
        native.offPage = setOf(codexTurn.messageIdHex)
        assertIdleInDetailsAfterExpiry()
    }

    /** An expired turn the chat still shows is working, also for a viewer who has no Stop. */
    @Test
    fun anExpiredTurnTheChatStillShowsReadsAsWorking() {
        val expired = codexTurn.copy(retentionExpiresAt = 5uL)
        native.records = native.records.map { if (it == codexTurn) expired else it }
        openDetails(codex.sender)
        composeRule.runOnIdle { controller.group = controller.group.copy(pendingConfirmation = true) }
        await { stops(codex) == 0 }
        settle()
        composeRule.onNodeWithText("Idle").assertDoesNotExist()
    }

    /** A turn the chat still shows after it expired, as it does an unread one, keeps its Stop. */
    @Test
    fun anExpiredTurnTheChatStillShowsCanBeStopped() {
        val expired = codexTurn.copy(retentionExpiresAt = 5uL)
        native.records = native.records.map { if (it == codexTurn) expired else it }
        openDetails(codex.sender)
        detailsStop(codex).assertIsEnabled().performClick()
        assertStopped(expired)
    }

    /**
     * MDK still holds the shown session's expired turn, and neither it nor the other session's running one is loaded.
     * The menu stops the running one.
     */
    @Test
    fun theMenuStopsAnotherSessionsTurnBehindAnExpiredOne() {
        val running = openBehindAnExpiringTurn(expiry = 5uL)
        await { working.map { it.rowId } == listOf(running.messageIdHex) }
        stopInMenu()
        assertStopped(running)
    }

    /** So do the details, whose activity page does not reach back to either. */
    @Test
    fun detailsStopAnotherSessionsTurnBehindAnExpiredOne() {
        val running = openBehindAnExpiringTurn(expiry = 5uL)
        composeRule.runOnIdle { activity.show(claude.sender) }
        await { stops(claude) == 1 }
        stopInDetails()
        assertStopped(running)
    }

    /** The other session's turn is found once the shown one expires, with nothing else happening in the chat. */
    @Test
    fun aTurnThatExpiresInAQuietChatUncoversAnotherSessions() {
        val expiry = System.currentTimeMillis() / 1_000 + EXPIRY_SECONDS
        val running = openBehindAnExpiringTurn(expiry.toULong())
        settle()
        assertEquals(listOf("n1"), working.map { it.turn })

        waitPast(expiry)
        await { working.map { it.rowId } == listOf(running.messageIdHex) }
        stopInMenu()
        assertStopped(running)
    }

    /** A page that lost its stream still lists a turn the chat has seen invalidated. Its Stop does not come back. */
    @Test
    fun aStalePageDoesNotBringBackAnInvalidatedTurnsStop() {
        openCodexFromThePage()
        breakPage()
        settle()
        val others = native.records - codexTurn
        composeRule.runOnIdle { load(others + codexTurn.copy(invalidationStatus = "LosingBranch")) }
        await { stops(codex) == 0 }
        settle()
        assertEquals("while its row is loaded", 0, stops(codex))
        composeRule.runOnIdle { load(others) }
        settle()
        assertEquals("once its row is not loaded", 0, stops(codex))
        assertEquals(listOf(claudeTurn.messageIdHex), working.map { it.rowId })
        // The page tells its turns again whenever the agents in the chat change.
        leave(claude)
        assertEquals("once another agent has left", 0, stops(codex))
        assertEquals(emptyList<String>(), working.map { it.rowId })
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
        native.failingWhen = { query ->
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

    /** Claude's reads fail from now on, and each of its sessions starts a turn, on the page and loaded if [loaded]. */
    private fun startBothWhileReadsFail(loaded: (TimelineMessageRecordFfi) -> Boolean = { true }) {
        native.failingSenders += claude.sender
        composeRule.runOnIdle {
            putOnPage(shownTurn)
            putOnPage(otherTurn)
            load(native.records.filter(loaded))
        }
    }

    /**
     * Opens a chat where the shown session's turn ended after another session's began, with the messages [since] then,
     * and gives that running one, which is among the loaded messages when [loaded].
     */
    private fun openWithAnEarlierTurnRunning(
        loaded: Boolean = true,
        since: List<TimelineMessageRecordFfi> = emptyList(),
    ): TimelineMessageRecordFfi {
        val earlier = claude.turn("o1", "old", 3)
        val ended = claude.turn("n1", "new", 1_000).finished()
        native.records = listOf(claude.session("old", 0), earlier) + since + claude.session("new", 999) + ended
        openOnTurn(ended, native.records.filter { loaded || it != earlier })
        return earlier
    }

    /**
     * Opens Claude's details in a chat whose loaded messages are a turn left open by a closed session and then [newer].
     * Far behind them and before the activity page runs turn "r1", with the row of its session when [sessionRow].
     */
    private fun showBehindClosedSession(
        newer: List<TimelineMessageRecordFfi>,
        sessionRow: Boolean,
    ) {
        val row = listOf(claude.session("live", 0)).filter { sessionRow }
        val recent = listOf(claude.session("old", 302).finished(), claude.turn("o1", "old", 303)) + newer
        native.records = row + claude.turn("r1", "live", 1) + claude.messages(300, from = 2) + recent
        native.offPage = native.records.filter { it !in recent }.mapTo(HashSet()) { it.messageIdHex }
        openOnTurn(recent.last(), recent)
        composeRule.runOnIdle { activity.show(claude.sender) }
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

    /**
     * Opens a chat whose shown session works on a turn that disappears at [expiry], and gives the turn another session
     * works on. Only the sessions' rows are loaded, and the activity page has neither turn.
     */
    private fun openBehindAnExpiringTurn(expiry: ULong): TimelineMessageRecordFfi {
        val running = claude.turn("o1", "old", 2)
        val expiring = shownTurn.copy(retentionExpiresAt = expiry)
        val sessions = listOf(claude.session("old", 1), claude.session("new", 7))
        native.records = listOf(sessions.first(), running, sessions.last(), expiring)
        native.offPage = setOf(running.messageIdHex, expiring.messageIdHex)
        openOnTurn(expiring, sessions)
        return running
    }

    /** Opens a chat that has not loaded Codex's turn, which expires soon, and gives when in seconds. */
    private fun openOnAnExpiringCodexTurn(): Long {
        val expiry = System.currentTimeMillis() / 1_000 + EXPIRY_SECONDS
        val expiring = codexTurn.copy(retentionExpiresAt = expiry.toULong())
        native.records = native.records.map { if (it == codexTurn) expiring else it }
        open(loaded = native.records.filter { it.sender == claude.sender })
        return expiry
    }

    /** Codex's details read Idle, without a Stop, once its turn expires with nothing else happening. */
    private fun assertIdleInDetailsAfterExpiry() {
        val expiry = openOnAnExpiringCodexTurn()
        composeRule.runOnIdle { activity.show(codex.sender) }
        await { stops(codex) == 1 }
        composeRule.onNodeWithText("Idle").assertDoesNotExist()

        waitPast(expiry)
        await { stops(codex) == 0 }
        settle()
        composeRule.onNodeWithText("Idle").assertExists()
    }

    /** Whether the agent button, or anything else, is described with [words]. */
    private fun shows(words: String): Boolean {
        val described = composeRule.onAllNodesWithContentDescription(words, substring = true)
        return described.fetchSemanticsNodes().isNotEmpty()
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

        /** Long enough for the page to fail and be retried first. */
        const val EXPIRY_SECONDS = 6L
    }
}
