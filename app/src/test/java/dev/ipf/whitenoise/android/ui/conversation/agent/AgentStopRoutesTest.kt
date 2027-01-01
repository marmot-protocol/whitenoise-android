package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.sendAgentRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Stop through the chat's real agent menu and Agent details, with two agents working at once: which agent and turn
 * the request names, a turn replaced under a held press, and details that cannot load.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class AgentStopRoutesTest : AgentStopRoutesCase() {
    /** In the menu each agent's Stop names that agent and its running turn, and the other agent keeps its own. */
    @Test
    fun menuStopNamesItsOwnAgentAndTurn() {
        openMenu()
        menuStop(codex.sender).performClick()
        assertStopped(codexTurn)
        menuStop(claude.sender).assertIsEnabled().performClick()
        assertStopped(codexTurn, claudeTurn)
    }

    /** Agent details stops the agent it shows, not the other one that is working. */
    @Test
    fun detailsStopNamesItsOwnAgentAndTurn() {
        openDetails(codex.sender)
        detailsStop(codex).performClick()
        assertStopped(codexTurn)
    }

    /** A finished turn that moves off Activity can still end a predecessor after the finished row is pruned. */
    @Test
    fun aSuccessorMovedBeforeActivityStillEndsItsPredecessorAfterPruning() {
        val session = claude.session("c", 1)
        val predecessor = claude.turn("c1", "c", 3)
        val successor = claude.turn("c2", "c", 5, version = 3).finished()
        val anchor = codex.session("x", 6)
        val edited = claude.turn("c2", "c", 7, version = 2).finished().copy(agentItemFirstEventMissing = true)
        val newest = codex.turn("x1", "x", 8)
        native.records = listOf(session, predecessor, anchor, edited, newest)
        native.failingSenders += claude.sender
        open(loaded = listOf(session, predecessor, anchor, newest))
        await { working.map { it.rowId }.toSet().containsAll(setOf(predecessor.messageIdHex, newest.messageIdHex)) }
        composeRule.runOnIdle { activity.show(claude.sender) }
        await { pagesOpened == 1 }
        settle()
        val reads = controller.agentTimeline.sessionReads

        composeRule.runOnIdle {
            native.records = listOf(session, predecessor, successor, anchor, newest)
            pushOffPage(successor)
        }
        await { successor.messageIdHex in reads.absentRows }
        assertTrue(successor.messageIdHex !in reads.projectionRemovals)
        val earliest = reads.nextSerial
        recoverReads(claude)
        await { (reads.latest[claude.sender]?.began ?: 0L) >= earliest }
        val old = checkNotNull(controller.agentTimeline.itemFor(predecessor))
        assertTrue("The read must restore the ending learned off the Activity page", old in reads.over)

        val afterPruning = reads.nextSerial
        composeRule.runOnIdle {
            native.remove(successor)
            activity.sessions?.refresh()
        }
        await { (reads.latest[claude.sender]?.began ?: 0L) >= afterPruning }
        settle()
        assertTrue(working.none { it.rowId == old.rowId })
        assertEquals(0, stops(claude))
        composeRule.onNodeWithContentDescription("Close").performClick()
        settle()
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        await { stops(codex) == 1 }
        menuStop(codex.sender).assertIsEnabled()
        menuStop(claude.sender).assertDoesNotExist()
        val sent = runBlocking { controller.sendAgentRequest(old, AgentRequest.Interrupt(words = "Stop"), "token") }
        assertNull(sent)
        assertStopped()
    }

    /** A press held in the menu while the next turn starts ends neither turn; a new press stops the new one. */
    @Test
    fun aPressHeldInTheMenuNeverStopsTheNextTurn() {
        openMenu()
        assertHeldPressIsDropped { menuStop(codex.sender) }
    }

    /** The same held press in Agent details. */
    @Test
    fun aPressHeldInDetailsNeverStopsTheNextTurn() {
        openDetails(codex.sender)
        assertHeldPressIsDropped { detailsStop(codex) }
    }

    /**
     * With the shortcut off the toolbar, Agent details is the only way to Stop. One agent whose read keeps failing
     * holds the overview back, but not the Stop of a turn the chat already shows.
     */
    @Test
    fun stopStaysReachableWhileAnotherAgentsReadFails() {
        native.failingSenders += codex.sender
        open(pinned = false)
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).assertDoesNotExist()
        composeRule.runOnIdle { checkNotNull(activity.detailsEntry {}).invoke() }
        await { native.failures > 1 && stops(claude) == 1 }
        assertNull("the overview must still be waiting", activity.sessions?.read(codex.sender))
        assertEquals("a turn the chat shows keeps its Stop too", 1, stops(codex))
        detailsStop(claude).performClick()
        assertStopped(claudeTurn)
    }

    /**
     * An agent that joins after the details have loaded and whose session cannot be read still has its page there, with
     * the Stop of its own turn. The page that was open keeps its agent, whose Stop stays where it is while the chips
     * come, when that agent finishes, and after a look at the log.
     */
    @Test
    fun anUnreadableAgentThatJoinsLaterCanBeStoppedInDetails() =
        joinUnreadable {
            composeRule.onNodeWithText("Activity").performClick()
            await { composeRule.onAllNodesWithContentDescription("Back").fetchSemanticsNodes().isNotEmpty() }
            // The log makes the sheet another height, and a press while it still moves would miss Back.
            settle()
            composeRule.onNodeWithContentDescription("Back").performClick()
            await { stops(claude) == 1 }
            settle()
        }

    /** The same in a window too short for the sheet, where the chips wait above the page. */
    @Test
    @Config(qualifiers = "en-rUS-w360dp-h480dp-mdpi")
    fun anUnreadableAgentThatJoinsLaterMovesNoStopInACappedSheet() = joinUnreadable()

    private fun joinUnreadable(lookAtTheLog: () -> Unit = {}) {
        native.records = native.records.filter { it.sender == claude.sender }
        open()
        composeRule.runOnIdle { checkNotNull(activity.detailsEntry {}).invoke() }
        await { activity.sessions?.read(claude.sender) != null && stops(claude) == 1 }
        val chipTag = "$AGENT_OVERVIEW_CHIP_TAG_PREFIX.${codex.sender}"
        val chip = composeRule.onNodeWithTag(chipTag)
        chip.assertDoesNotExist()
        val before = onScreen(detailsStop(claude))

        native.failingSenders += codex.sender
        composeRule.runOnIdle { show(native.records + codexTurn) }
        await { native.failures > 1 && working.size == 2 }
        settle()
        assertEquals("the chips must not move Stop", before, onScreen(detailsStop(claude)))
        composeRule.runOnIdle { show(native.records - codexTurn + codexTurn.finished()) }
        await { working.size == 1 }
        settle()
        assertEquals("Stop must stay when the other agent is done", before, onScreen(detailsStop(claude)))
        lookAtTheLog()
        assertEquals("nor may the log and Back move it", before, onScreen(detailsStop(claude)))
        composeRule.runOnIdle { show(native.records - codexTurn.finished() + codexTurn) }
        await { working.size == 2 }
        composeRule.waitForIdle()
        assertNull("its session must still be unread", activity.sessions?.read(codex.sender))
        assertEquals(1, stops(claude))
        val vertical = SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        composeRule.onNode(hasScrollToNodeAction() and vertical).performScrollToNode(hasTestTag(chipTag))
        chip.performClick()
        await { stops(codex) == 1 }
        // Stop first reads whether the turn is still running, so a press while that fails too sends nothing and can
        // be repeated.
        detailsStop(codex).performClick()
        settle()
        assertStopped()
        detailsStop(codex).assertIsEnabled()

        native.failingSenders -= codex.sender
        detailsStop(codex).performClick()
        assertStopped(codexTurn)
    }

    /** While nothing is read yet, the title already names the only agent left when the other one is blocked. */
    @Test
    fun theLoadingTitleNamesNoBlockedAgent() = assertLoadingTitleDrops { block(codex) }

    /** The same when the other agent leaves the chat. */
    @Test
    fun theLoadingTitleNamesNoDepartedAgent() = assertLoadingTitleDrops { leave(codex) }

    private fun assertLoadingTitleDrops(removeCodex: () -> Unit) {
        native.failingSenders += listOf(claude.sender, codex.sender)
        open(pinned = false)
        val left = "${name(claude)} agent"
        composeRule.runOnIdle { checkNotNull(activity.detailsEntry {}).invoke() }
        await { native.failures > 1 && stops(codex) == 1 }
        composeRule.onNodeWithText("Agents in this chat").assertExists()

        removeCodex()
        composeRule.onNodeWithTag(AGENT_OVERVIEWS_LOADING_TAG).assertExists()
        composeRule.onNodeWithText("Agents in this chat").assertDoesNotExist()
        composeRule.onNodeWithText(left).assertExists()
    }

    /**
     * A chat whose agents have no readable session opens on the log. A turn that starts there leaves the log in place,
     * and Back leads to that agent's page with its Stop.
     */
    @Test
    fun aStartingTurnLeavesTheOpenLogInPlace() {
        native.records = emptyList()
        open()
        composeRule.runOnIdle { activity.show() }
        await { composeRule.onAllNodesWithText("Agent activity").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithContentDescription("Back").assertDoesNotExist()

        composeRule.runOnIdle { show(listOf(claudeTurn)) }
        await { working.size == 1 }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Agent activity").assertExists()
        assertEquals("the log has no Stop", 0, stops(claude))

        composeRule.onNodeWithContentDescription("Back").performClick()
        await { stops(claude) == 1 }
        detailsStop(claude).performClick()
        assertStopped(claudeTurn)
    }

    /** Blocking the agent on show takes its name and Stop away, and the other agent's page waits for its chip. */
    @Test
    fun aBlockedAgentOnShowLeavesNoOtherAgentInItsPlace() {
        openDetails(codex.sender)
        val name = name(codex)
        block(codex)
        assertOnlyTheChipOpensClaude(name)
    }

    /** The same when the agent on show leaves the chat, whose earlier rows and turn are still loaded. */
    @Test
    fun aDepartedAgentOnShowLeavesNoOtherAgentInItsPlace() {
        openDetails(codex.sender)
        val name = name(codex)
        leave(codex)
        assertOnlyTheChipOpensClaude(name)
    }

    /** Agent details opened from Chat details after an agent left mid-turn offer the other agent alone. */
    @Test
    fun detailsOpenedAfterAnAgentLeftOfferOnlyTheOther() {
        open()
        await { working.size == 2 }
        val name = name(codex)
        leave(codex)
        composeRule.runOnIdle { checkNotNull(activity.detailsEntry {}).invoke() }
        await { stops(claude) == 1 }
        assertCodexIsGone(name)
        composeRule.onNodeWithText("Agents in this chat").assertDoesNotExist()
        detailsStop(claude).performClick()
        assertStopped(claudeTurn)
    }

    /** A roster that is not verified cannot prove that an agent left, so its Stop stays. */
    @Test
    fun anUnverifiedRosterKeepsTheStop() {
        openDetails(codex.sender)
        leave(codex, verified = false)
        assertEquals(1, stops(codex))
        detailsStop(codex).assertIsEnabled()
    }

    /** Without another agent the sheet keeps only its way to the log. */
    @Test
    fun aBlockedOnlyAgentLeavesOnlyTheLogRow() {
        native.records = native.records.filter { it.sender == codex.sender }
        openDetails(codex.sender)
        val name = name(codex)
        block(codex)
        assertCodexIsGone(name)
        assertTrue(composeRule.onAllNodesWithText("Agent activity").fetchSemanticsNodes().isNotEmpty())
        assertStopped()
    }

    /** While the details still load, a second agent starting work leaves the first one's Stop where it was. */
    @Test
    fun anotherAgentStartingMovesNoStopWhileDetailsLoad() {
        native.failingSenders += codex.sender
        native.records = native.records - codexTurn
        open(pinned = false)
        composeRule.runOnIdle { checkNotNull(activity.detailsEntry {}).invoke() }
        await { native.failures > 1 && stops(claude) == 1 }
        val before = onScreen(detailsStop(claude))
        composeRule.runOnIdle { show(native.records + codexTurn) }
        await { stops(codex) == 1 }
        assertEquals(before, onScreen(detailsStop(claude)))
        composeRule.runOnIdle { show(native.records.map { if (it == codexTurn) it.finished() else it }) }
        await { stops(codex) == 0 }
        assertEquals(before, onScreen(detailsStop(claude)))
    }

    /** While the details of one agent load, blocking it leaves the other agent's Stop and the log in reach. */
    @Test
    fun aBlockedAgentLeavesTheOthersStopWhileDetailsLoad() = assertOthersOfferedWhileDetailsLoad { block(claude) }

    /** The same when that agent leaves the chat. */
    @Test
    fun aDepartedAgentLeavesTheOthersStopWhileDetailsLoad() = assertOthersOfferedWhileDetailsLoad { leave(claude) }

    /** Back in the chat while the details still load, that agent has its own Stop again, where it was, and no other. */
    @Test
    fun anAgentThatRejoinsWhileItsDetailsLoadIsShownAlone() {
        native.failingSenders += codex.sender
        open(pinned = false)
        composeRule.runOnIdle { activity.show(claude.sender) }
        await { native.failures > 1 && stops(claude) == 1 && working.size == 2 }
        val before = onScreen(detailsStop(claude))
        val members = controller.members
        leave(claude)
        assertEquals(1, stops(codex))

        composeRule.runOnIdle { controller.members = members }
        await { stops(claude) == 1 }
        settle()
        composeRule.onNodeWithTag(AGENT_OVERVIEWS_LOADING_TAG).assertExists()
        assertEquals("the details are Claude's", 0, stops(codex))
        composeRule.onAllNodesWithText(name(codex)).assertCountEquals(0)
        assertFalse(before.isEmpty)
        detailsStop(claude).performClick()
        assertStopped(claudeTurn)
    }

    private fun assertOthersOfferedWhileDetailsLoad(removeClaude: () -> Unit) {
        native.failingSenders += codex.sender
        open(pinned = false)
        composeRule.runOnIdle { activity.show(claude.sender) }
        await { native.failures > 1 && stops(claude) == 1 && working.size == 2 }
        assertEquals("the details are Claude's", 0, stops(codex))
        composeRule.onNodeWithText("Activity").assertDoesNotExist()
        val before = onScreen(detailsStop(claude))

        removeClaude()
        composeRule.onNodeWithTag(AGENT_OVERVIEWS_LOADING_TAG).assertExists()
        assertEquals(0, stops(claude))
        assertEquals(1, stops(codex))
        assertFalse("no other Stop may take its place", before.overlaps(onScreen(detailsStop(codex))))
        composeRule.onNodeWithText("Activity").performClick()
        await { composeRule.onAllNodesWithText("Agent activity").fetchSemanticsNodes().isNotEmpty() }
        composeRule.onNodeWithTag(AGENT_OVERVIEWS_LOADING_TAG).assertDoesNotExist()

        settle()
        composeRule.onNodeWithContentDescription("Back").performClick()
        await { stops(codex) == 1 }
        settle()
        native.failingSenders -= codex.sender
        detailsStop(codex).performClick()
        assertStopped(codexTurn)
    }

    /** Nothing in Agent details shows Codex, once called [name], any more. The recorded harness line says Codex too. */
    private fun assertCodexIsGone(name: String) {
        composeRule.onAllNodesWithText(name).assertCountEquals(0)
        composeRule.onNodeWithTag("$AGENT_OVERVIEW_CHIP_TAG_PREFIX.${codex.sender}").assertDoesNotExist()
        composeRule.onNodeWithTag(AGENT_OVERVIEW_RETRY_TAG).assertDoesNotExist()
        assertEquals(0, stops(codex))
        composeRule.onNodeWithContentDescription("Close").assertExists()
    }

    /** Codex, once called [name], is gone, and Claude's page with its Stop opens only from Claude's chip. */
    private fun assertOnlyTheChipOpensClaude(name: String) {
        assertCodexIsGone(name)
        assertEquals("another agent's Stop must not take its place", 0, stops(claude))

        composeRule.onNodeWithTag("$AGENT_OVERVIEW_CHIP_TAG_PREFIX.${claude.sender}").performClick()
        await { stops(claude) == 1 }
        detailsStop(claude).performClick()
        assertStopped(claudeTurn)
    }

    /** Presses [stop], replaces Codex's turn while it is held and lets go, then presses the new turn's Stop. */
    private fun assertHeldPressIsDropped(stop: () -> SemanticsNodeInteraction) {
        val next = codex.turn("x2", "x", 6)
        stop().performTouchInput { down(center) }
        composeRule.runOnIdle { show(native.records.map { if (it == codexTurn) it.finished() else it } + next) }
        await { working.any { it.rowId == next.messageIdHex } }
        composeRule.waitForIdle()
        stop().performTouchInput { up() }
        settle()
        assertStopped()
        stop().performClick()
        assertStopped(next)
    }
}
