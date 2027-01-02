package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.ui.test.hasTextExactly
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.whitenoise.android.core.IdentityFormatter
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Agent details opened from a "Working" line of an agent that works on a turn in each of two sessions. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class AgentLineTurnTest : AgentStopRoutesCase() {
    private val older = claude.turn("c1", "c", at = 60)
    private val newer = claude.turn("d1", "d", at = 7_200)

    /** Gives Claude two sessions, each with an open turn. */
    @Before
    fun twoOpenTurns() {
        native.records = listOf(claude.session("c", 1), codex.session("x", 2), claude.session("d", 5), older, newer)
    }

    /** Stop goes to the tapped line's turn, which the details tell apart by the time it started. */
    @Test
    fun eachWorkingLineStopsItsOwnTurn() {
        open()
        tap(older)
        composeRule.onNodeWithText(status("Working", older)).assertExists()
        detailsStop(claude).performClick()
        assertStopped(older)
        closeDetails()

        tap(newer)
        composeRule.onNodeWithText(status("Working", newer)).assertExists()
        detailsStop(claude).performClick()
        assertStopped(older, newer)
    }

    /** The other turn can be on the activity page alone. The time stays while a Stop is on its way. */
    @Test
    fun aTurnOutsideTheLoadedMessagesIsToldApartToo() {
        open()
        composeRule.runOnIdle { load(native.records - older) }
        tap(newer)
        composeRule.onNodeWithText(status("Working", newer)).assertExists()
        detailsStop(claude).performClick()
        assertStopped(newer)
        await { composeRule.onAllNodesWithText(status("Stopping…", newer)).fetchSemanticsNodes().isNotEmpty() }
    }

    /** When the tapped turn ends, its Stop goes and no other turn's takes the place, until the agent is picked anew. */
    @Test
    fun anEndedTurnLeavesItsStopToNoOther() {
        open()
        tap(older)
        composeRule.runOnIdle { show(native.records.map { if (it == older) it.finished() else it }) }
        await { stops(claude) == 0 }
        settle()
        assertEquals(0, stops(claude))

        chip(codex.sender).performClick()
        await { stops(claude) == 0 && activity.sessions?.read(codex.sender) != null }
        chip(claude.sender).performClick()
        await { stops(claude) == 1 }
        detailsStop(claude).performClick()
        assertStopped(newer)
    }

    /** A newer turn in the tapped turn's own session replaced it, so there is nothing left to stop there. */
    @Test
    fun aReplacedTurnLeavesItsStopToNoOther() {
        open()
        tap(older)
        composeRule.runOnIdle { show(native.records + claude.turn("c2", "c", at = 7_300)) }
        await { stops(claude) == 0 }
        settle()
        assertEquals(0, stops(claude))
        composeRule.onNodeWithText(status("Ended", older)).assertExists()
    }

    /** Neither turn can be stopped from here once the agent left. */
    @Test
    fun aDepartedAgentsTurnHasNoStop() {
        open()
        tap(older)
        leave(claude)
        assertEquals(0, stops(claude))
    }

    /** After closing, the details open for the agent again and stop its newest turn, as the menu does. */
    @Test
    fun closingForgetsTheTappedTurn() {
        open()
        tap(older)
        closeDetails()
        composeRule.runOnIdle { activity.show(claude.sender) }
        await { stops(claude) == 1 }
        composeRule.onNodeWithText(status("Working", older)).assertDoesNotExist()
        detailsStop(claude).performClick()
        assertStopped(newer)
    }

    /** The time is there with one turn open too, since another one can run where the chat has not looked. */
    @Test
    fun aSingleOpenTurnShowsItsTimeToo() {
        native.records -= newer
        open()
        tap(older)
        composeRule.onNodeWithText(status("Working", older)).assertExists()
        detailsStop(claude).performClick()
        assertStopped(older)
    }

    /** The tapped turn still reads as working, beside its Stop, once the agent's latest one elsewhere has ended. */
    @Test
    fun anOlderSessionsTurnStillReadsAsWorking() {
        native.records = native.records.map { if (it == newer) it.finished() else it }
        open()
        tap(older)
        composeRule.onNodeWithText("Idle").assertDoesNotExist()
        composeRule.onNodeWithText(status("Working", older)).assertExists()
        detailsStop(claude).performClick()
        assertStopped(older)
    }

    /** Every value the transcript's rows read stays equal between updates, or each update would redraw all of them. */
    @Test
    fun theTranscriptsValuesStayEqual() {
        open()
        val first = activity.transcriptLocals().map { it.value }
        assertEquals(first, activity.transcriptLocals().map { it.value })
    }

    /**
     * The tapped turn keeps its Stop while another agent's failing read keeps the details loading, also after the
     * agent's latest turn, in its newer session, has ended.
     */
    @Test
    fun anOlderSessionsTurnCanBeStoppedWhileTheDetailsLoad() {
        native.records = native.records.map { if (it == newer) it.finished() else it }
        native.failingSenders += codex.sender
        open()
        tap(older)
        composeRule.onNodeWithTag(AGENT_OVERVIEWS_LOADING_TAG).assertExists()
        detailsStop(claude).performClick()
        assertStopped(older)
    }

    /**
     * The end of the tapped turn can reach the activity page alone, while its row is not loaded and the agent's reads
     * fail. Its Stop goes, and the agent's other turn goes on.
     */
    @Test
    fun aTurnThatEndsOnThePageAloneLosesItsStop() {
        open()
        tap(older)
        composeRule.runOnIdle { load(native.records - older) }
        settle()
        assertEquals(1, stops(claude))
        native.failingSenders += claude.sender
        composeRule.runOnIdle { putOnPage(claude.turn("c1", "c", at = 60, version = 2).finished()) }
        await { stops(claude) == 0 }
        composeRule.onNodeWithText(status("Finished", older)).assertExists()
        assertEquals(listOf(newer.messageIdHex), working.filter { it.agentPubkeyHex == claude.sender }.map { it.rowId })
    }

    /**
     * The end of the tapped turn can be in the agent's latest read alone, when the turn's own read then fails. Its Stop
     * goes all the same.
     */
    @Test
    fun aTurnThatEndsInTheAgentsReadAloneLosesItsStop() {
        native.records -= newer
        open()
        tap(older)
        composeRule.runOnIdle { load(native.records - older) }
        settle()
        assertEquals(1, stops(claude))
        val ended = {
            activity.sessions
                ?.read(claude.sender)
                ?.turn
                ?.state
                ?.isOpen == false
        }
        native.failingWhen = { ended() }
        native.put(claude.turn("c1", "c", at = 60, version = 2).finished())
        await { ended() && stops(claude) == 0 }
        settle()
        assertEquals(0, stops(claude))
    }

    /**
     * The agent's latest read can find the tapped turn over while a newer session's still runs, and the turn's own read
     * then fails. Its Stop goes all the same, and the newer turn goes on.
     */
    @Test
    fun aTurnTheAgentsReadFoundOverLosesItsStop() {
        open()
        tap(older)
        composeRule.runOnIdle { load(native.records - older) }
        settle()
        assertEquals(1, stops(claude))
        val over = {
            val read = activity.sessions?.read(claude.sender)
            read != null && older.messageIdHex in read.checked
        }
        native.failingWhen = { over() }
        native.put(claude.turn("c1", "c", at = 60, version = 2).finished())
        await { over() && stops(claude) == 0 }
        settle()
        assertEquals(0, stops(claude))
        assertEquals(listOf(newer.messageIdHex), working.filter { it.agentPubkeyHex == claude.sender }.map { it.rowId })
    }

    /** A tapped turn whose row moves to before the activity page still runs, and keeps its Stop. */
    @Test
    fun aTurnMovedBeforeThePageKeepsItsStop() {
        open()
        tap(older)
        composeRule.runOnIdle { load(native.records - older) }
        settle()
        composeRule.runOnIdle { moveBeforePage(older) }
        settle()
        await { stops(claude) == 1 }
        detailsStop(claude).performClick()
        assertStopped(older)
    }

    /**
     * A turn that replaced the tapped one can be on the activity page alone, while the agent's reads fail. The tapped
     * turn's Stop goes when that turn starts and does not come back when it ends.
     */
    @Test
    fun aTurnReplacedOnThePageAloneLosesItsStop() {
        open()
        tap(older)
        native.failingSenders += claude.sender
        composeRule.runOnIdle { putOnPage(claude.turn("c2", "c", at = 7_300)) }
        await { stops(claude) == 0 }
        composeRule.runOnIdle { putOnPage(claude.turn("c2", "c", at = 7_300, version = 2).finished()) }
        settle()
        assertEquals(0, stops(claude))
        composeRule.onNodeWithText(status("Ended", older)).assertExists()
    }

    /** A turn seen to end on the page alone gets no Stop back once newer messages push its row off the page. */
    @Test
    fun aTurnSeenToEndKeepsNoStopOnceItsRowLeavesThePage() {
        openWithTheTappedTurnUnreadable()
        composeRule.runOnIdle { putOnPage(claude.turn("c1", "c", at = 60, version = 2).finished()) }
        await { stops(claude) == 0 }
        composeRule.runOnIdle { pushOffPage(older) }
        settle()
        assertEquals(0, stops(claude))
        composeRule.onNodeWithText(status("Finished", older)).assertExists()
    }

    /** Nor does one seen to end among the loaded messages alone, once the chat shows other messages. */
    @Test
    fun aTurnSeenToEndKeepsNoStopOnceItsRowIsNoLongerLoaded() {
        openWithTheTappedTurnUnreadable()
        composeRule.runOnIdle { load(native.records + claude.turn("c1", "c", at = 60, version = 2).finished() - older) }
        await { stops(claude) == 0 }
        composeRule.runOnIdle { load(native.records - older) }
        settle()
        assertEquals(0, stops(claude))
    }

    /** Nor does a turn that was seen to be replaced, once the later one has left the page. */
    @Test
    fun aReplacedTurnKeepsNoStopOnceItsSuccessorLeavesThePage() {
        openWithTheTappedTurnUnreadable()
        val next = claude.turn("c2", "c", at = 7_300)
        composeRule.runOnIdle { putOnPage(next) }
        await { stops(claude) == 0 }
        composeRule.runOnIdle {
            pushOffPage(older)
            pushOffPage(newer)
            pushOffPage(next)
        }
        settle()
        assertEquals(0, stops(claude))
        composeRule.onNodeWithText(status("Ended", older)).assertExists()
    }

    /**
     * Nor once the later one expires while no read of the agent has succeeded, also when the page updates after that or
     * MDK takes the row out of the chat. A read that succeeds after that finds the tapped turn the newest of its
     * session, and does not bring it back either.
     */
    @Test
    fun aReplacedTurnKeepsNoStopOnceItsSuccessorExpires() {
        native.failingSenders += claude.sender
        open()
        composeRule.onNodeWithTag(older.messageIdHex).performClick()
        await { stops(claude) == 1 }
        val expiry = System.currentTimeMillis() / 1_000 + EXPIRY_SECONDS
        val next = claude.turn("c2", "c", at = 7_300).copy(retentionExpiresAt = expiry.toULong())
        composeRule.runOnIdle { putOnPage(next) }
        await { stops(claude) == 0 }
        waitPast(expiry)
        val updates = listOf({ putOnPage(codex.turn("x2", "x", at = 7_400)) }, { takeFromChat(next) })
        updates.forEach { update ->
            composeRule.runOnIdle { update() }
            settle()
            assertEquals(0, stops(claude))
            composeRule.onNodeWithText(status("Ended", older)).assertExists()
        }
        closeDetails()
        await { working.filter { it.agentPubkeyHex == claude.sender }.map { it.rowId } == listOf(newer.messageIdHex) }
        composeRule.runOnIdle { native.put(claude.turn("d1", "d", at = 7_200, version = 2).finished()) }
        recoverReads(claude)
        assertEquals(emptyList<String>(), working.filter { it.agentPubkeyHex == claude.sender }.map { it.rowId })
        composeRule.onNodeWithTag(older.messageIdHex).performClick()
        settle()
        assertEquals(0, stops(claude))
        composeRule.onNodeWithText(status("Ended", older)).assertExists()
    }

    /**
     * Nor when both began while the reads failed and the later one was among the loaded messages alone, once the chat
     * shows other messages.
     */
    @Test
    fun aReplacedTurnKeepsNoStopOnceItsSuccessorIsNoLongerLoaded() {
        native.records -= older
        open()
        await { activity.sessions?.read(claude.sender) != null }
        settle()
        native.failingSenders += claude.sender
        composeRule.runOnIdle { load(native.records + older) }
        tap(older)
        composeRule.runOnIdle { load(native.records + older + claude.turn("c2", "c", at = 7_300)) }
        await { stops(claude) == 0 }
        composeRule.runOnIdle { load(native.records) }
        settle()
        assertEquals(0, stops(claude))
        composeRule.onNodeWithText(status("Ended", older)).assertExists()
    }

    /** A later turn that was deleted, which MDK still holds, replaced nothing: the tapped one gets its Stop back. */
    @Test
    fun aTurnWhoseSuccessorWasDeletedIsStoppedAgain() {
        val next = claude.turn("c2", "c", at = 7_300)
        open()
        tap(older)
        composeRule.runOnIdle { putOnPage(next) }
        await { stops(claude) == 0 }
        settle()
        composeRule.runOnIdle { putOnPage(next.copy(deleted = true)) }
        await { stops(claude) == 1 }
        detailsStop(claude).performClick()
        assertStopped(older)
    }

    /** A tapped turn whose row leaves the chat before it ends has ended too. */
    @Test
    fun aRemovedTurnLosesItsStop() {
        openWithTheTappedTurnUnreadable()
        composeRule.runOnIdle { takeFromChat(older) }
        await { stops(claude) == 0 }
        settle()
        assertEquals(0, stops(claude))
        composeRule.onNodeWithText(status("Ended", older)).assertExists()
    }

    /** A turn that expires while nothing else happens has ended too, though MDK still holds its row. */
    @Test
    fun aTurnThatExpiresInAQuietChatLosesItsStop() {
        val expiry = System.currentTimeMillis() / 1_000 + EXPIRY_SECONDS
        val expiring = older.copy(retentionExpiresAt = expiry.toULong())
        native.records = native.records.map { if (it == older) expiring else it }
        open()
        tap(expiring)
        composeRule.runOnIdle { load(native.records - expiring) }
        settle()
        assertEquals(1, stops(claude))

        waitPast(expiry)
        await { stops(claude) == 0 }
        composeRule.onNodeWithText(status("Ended", older)).assertExists()
    }

    /** So has one whose deadline became known, in the same version, only on the page after its details were opened. */
    @Test
    fun aTurnThatGetsItsDeadlineOnThePageAloneLosesItsStop() {
        native.failingSenders += claude.sender
        open()
        composeRule.onNodeWithTag(older.messageIdHex).performClick()
        await { stops(claude) == 1 }
        composeRule.runOnIdle { load(native.records - older) }
        val expiry = System.currentTimeMillis() / 1_000 + EXPIRY_SECONDS
        composeRule.runOnIdle { putOnPage(older.copy(retentionExpiresAt = expiry.toULong())) }
        settle()
        assertEquals(1, stops(claude))

        waitPast(expiry)
        await { stops(claude) == 0 }
        composeRule.onNodeWithText(status("Ended", older)).assertExists()
    }

    /** A turn the chat saw invalidated stays ended once its row is not loaded, though the page still lists it. */
    @Test
    fun anInvalidatedTurnGetsNoStopBackFromThePage() {
        openWithTheTappedTurnUnreadable()
        val others = native.records - older
        composeRule.runOnIdle { load(listOf(older.copy(invalidationStatus = "LosingBranch")) + others) }
        await { stops(claude) == 0 }
        composeRule.runOnIdle { load(others) }
        settle()
        assertEquals(0, stops(claude))
        composeRule.onNodeWithText(status("Ended", older)).assertExists()
    }

    @Test
    fun invalidationOutsideBothWindowsEndsTheOpenDetailsWhileReadsFail() {
        open()
        tap(older)
        native.failingSenders += claude.sender
        composeRule.runOnIdle {
            pushOffPage(older)
            load(native.records - older)
        }
        settle()
        assertEquals(1, stops(claude))

        composeRule.runOnIdle { native.remove(older, TimelineRemoveReasonFfi.INVALIDATED) }
        await { stops(claude) == 0 }
        composeRule.onNodeWithText(status("Ended", older)).assertExists()
    }

    @Test
    fun openDetailsCanStopTheSelectedTurnAfterItsSessionChanges() {
        open()
        tap(older)
        val moved = claude.turn("c1", "moved", at = 60, version = 2).copy(messageIdHex = older.messageIdHex)
        composeRule.runOnIdle { show(native.records.map { if (it == older) moved else it }) }
        await {
            val turns =
                activity.sessions
                    ?.read(claude.sender)
                    ?.turns
                    .orEmpty()
            turns.any { it.rowId == moved.messageIdHex && it.namedSession == "moved" }
        }
        settle()
        composeRule.onNodeWithText(status("Working", moved)).assertExists()
        detailsStop(claude).performClick()
        assertStopped(moved)
    }

    /** The details say how the turn ended, also when the next one of its session began before they could read it. */
    @Test
    fun aTurnThatFinishedBeforeTheNextBeganShowsHowItEnded() {
        val shown = older.copy(messageIdHex = "c1".repeat(32))
        native.records = native.records.map { if (it == older) shown else it }
        open()
        tap(shown)
        composeRule.runOnIdle { load(native.records - shown) }
        settle()
        val finished = claude.turn("c1", "c", at = 60, version = 2).finished().copy(messageIdHex = shown.messageIdHex)
        native.records = native.records.map { if (it == shown) finished else it } + claude.turn("c2", "c", at = 7_300)
        composeRule.runOnIdle { activity.sessions?.refresh() }
        await { stops(claude) == 0 }
        await { composeRule.onAllNodesWithText(status("Finished", older)).fetchSemanticsNodes().isNotEmpty() }
    }

    /** So does one that was opened before its first event came, which put it at an earlier time. */
    @Test
    fun aTurnThatMovedAndFinishedShowsHowItEnded() {
        val edited = older.copy(messageIdHex = "c1".repeat(32), agentItemFirstEventMissing = true)
        native.records = native.records.map { if (it == older) edited else it }
        open()
        tap(edited)
        composeRule.runOnIdle { load(native.records - edited) }
        settle()
        val finished = claude.turn("c1", "c", at = 40, version = 2).finished().copy(messageIdHex = edited.messageIdHex)
        val others = native.records - edited
        native.records = others.take(1) + finished + others.drop(1) + claude.turn("c2", "c", at = 7_300)
        composeRule.runOnIdle { activity.sessions?.refresh() }
        await { stops(claude) == 0 }
        await { composeRule.onAllNodesWithText(status("Finished", finished)).fetchSemanticsNodes().isNotEmpty() }
    }

    /** A turn opened from an older activity page can be of an agent that neither the chat nor the latest page shows. */
    @Test
    fun aTurnFromAnOlderPageShowsItsOwnAgent() {
        native.records += codexTurn
        native.offPage = native.records.filter { it.sender == codex.sender }.mapTo(HashSet()) { it.messageIdHex }
        native.failingSenders += claude.sender
        open(loaded = native.records.filter { it.sender == claude.sender })
        val turn = checkNotNull(controller.agentTimeline.itemFor(codexTurn))
        composeRule.runOnIdle { activity.show(codex.sender, turn) }
        await { stops(codex) == 1 }
        composeRule.onNodeWithTag(AGENT_OVERVIEWS_LOADING_TAG).assertExists()
        composeRule.onNodeWithText("Agents in this chat").assertExists()

        recoverReads(claude)
        await { composeRule.onAllNodesWithTag(AGENT_OVERVIEWS_LOADING_TAG).fetchSemanticsNodes().isEmpty() }
        chip(codex.sender).assertExists()
        composeRule.onNodeWithText(status("Working", codexTurn)).assertExists()
    }

    /**
     * An ended turn of the same moment is loaded in the chat, and the running one is on the page alone. The ended one's
     * row ID sorts later, but MDK has the running one last, so it keeps its Stop.
     */
    @Test
    fun anEndedTurnOfTheSameMomentHidesNoRunningOne() {
        open()
        tap(older)
        val ended = claude.turn("c9", "c", at = 60).finished()
        composeRule.runOnIdle { loadUpTo(ended, later = older) }
        await {
            activity.sessions
                ?.read(claude.sender)
                ?.checked
                ?.containsKey(ended.messageIdHex) == true
        }
        settle()
        composeRule.onNodeWithText(status("Working", older)).assertExists()
        detailsStop(claude).performClick()
        assertStopped(older)
    }

    /** Codex cannot be read, so the details keep loading. They show the tapped agent alone, also once its turn ends. */
    @Test
    fun whileTheyLoadTheDetailsShowTheTappedAgentAlone() {
        native.records += codexTurn
        native.failingSenders += codex.sender
        open()
        await { working.any { it.agentPubkeyHex == codex.sender } }
        tap(older)
        composeRule.onNodeWithTag(AGENT_OVERVIEWS_LOADING_TAG).assertExists()
        assertEquals(0, stops(codex))

        val ended = claude.turn("c1", "c", at = 60, version = 2).finished()
        composeRule.runOnIdle { show(native.records.map { if (it == older) ended else it }) }
        await { stops(claude) == 0 }
        settle()
        composeRule.onNodeWithTag(AGENT_OVERVIEWS_LOADING_TAG).assertExists()
        composeRule.onNodeWithText(status("Finished", older)).assertExists()
        assertEquals(0, stops(codex))
        assertEquals(0, stops(claude))
    }

    /** Once the tapped turn's agent leaves, the details that keep loading offer the other agent's Stop and the log. */
    @Test
    fun aDepartedAgentsTurnLeavesTheOtherAgentsStopWhileTheyLoad() {
        native.records += codexTurn
        native.failingSenders += codex.sender
        open()
        await { working.any { it.agentPubkeyHex == codex.sender } }
        tap(older)
        assertEquals(0, stops(codex))

        leave(claude)
        assertEquals(0, stops(claude))
        composeRule.onNodeWithTag(AGENT_OVERVIEWS_LOADING_TAG).assertExists()
        composeRule.onNodeWithText("Activity").assertExists()
        native.failingSenders -= codex.sender
        detailsStop(codex).performClick()
        assertStopped(codexTurn)
    }

    /** While a turn's first event is missing the time it started is unknown, so none is shown. */
    @Test
    fun aTurnWithoutItsFirstEventShowsNoTime() {
        val late = older.copy(agentItemFirstEventMissing = true)
        native.records = native.records.map { if (it == older) late else it }
        open()
        tap(late)
        composeRule.onNode(hasTextExactly("Working")).assertExists()
        composeRule.onNodeWithText(status("Working", older)).assertDoesNotExist()

        composeRule.runOnIdle { show(native.records.map { if (it == late) older else it }) }
        await { composeRule.onAllNodesWithText(status("Working", older)).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Opens the older turn's details with its row outside the loaded messages, and lets Claude's reads fail. */
    private fun openWithTheTappedTurnUnreadable() {
        open()
        tap(older)
        composeRule.runOnIdle { load(native.records - older) }
        settle()
        native.failingSenders += claude.sender
    }

    private fun tap(turn: TimelineMessageRecordFfi) {
        await { activity.sessions?.read(claude.sender) != null }
        composeRule.onNodeWithTag(turn.messageIdHex).performClick()
        await { stops(claude) == 1 }
        settle()
    }

    private fun closeDetails() {
        composeRule.onNodeWithContentDescription("Close").performClick()
        await { stops(claude) == 0 }
    }

    private fun chip(hex: String) = composeRule.onNodeWithTag("$AGENT_OVERVIEW_CHIP_TAG_PREFIX.$hex")

    private fun status(
        word: String,
        turn: TimelineMessageRecordFfi,
    ) = "$word · ${IdentityFormatter.clockTime(turn.timelineAt, force24Hour = false)}"

    private companion object {
        const val EXPIRY_SECONDS = 6L
    }
}
