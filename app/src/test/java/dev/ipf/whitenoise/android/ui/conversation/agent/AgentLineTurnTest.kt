package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.TimelineMessageRecordFfi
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

    /** With one turn open there is nothing to tell apart, so the status has no time. */
    @Test
    fun aSingleOpenTurnShowsNoTime() {
        native.records -= newer
        open()
        tap(older)
        composeRule.onNodeWithText(status("Working", older)).assertDoesNotExist()
        detailsStop(claude).performClick()
        assertStopped(older)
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
}
