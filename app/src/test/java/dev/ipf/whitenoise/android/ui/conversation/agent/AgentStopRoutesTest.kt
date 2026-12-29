package dev.ipf.whitenoise.android.ui.conversation.agent

import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.ConversationOpenModeFfi
import dev.ipf.marmotkit.ConversationWindowSubscription
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineMessagesSubscription
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.state.COMPOSER_TOOLBAR_SETTING
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.saveSetting
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Stop through the chat's real agent menu and Agent details, with two agents working at once: which agent and turn
 * the request names, a turn replaced under a held press, and details that cannot load.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class AgentStopRoutesTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val claude = AgentHistoryRows()
    private val codex = AgentHistoryRows("55".repeat(32))
    private val claudeTurn = claude.turn("c1", "c", 3)
    private val codexTurn = codex.turn("x1", "x", 4)
    private val native =
        FakeAgentTimeline().apply {
            records = listOf(claude.session("c", 1), codex.session("x", 2), claudeTurn, codexTurn)
        }

    /** The tags of every request that left the chat. */
    private val published = CopyOnWriteArrayList<List<List<String>>>()
    private val harness = AgentTranscriptHarness()
    private lateinit var state: WhiteNoiseAppState
    private lateinit var controller: ConversationController
    private lateinit var activity: ConversationAgentActivity
    private var working = emptyList<AgentItem>()

    /** Closes the chat. */
    @After
    fun close() {
        controller.onCleared()
    }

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
     * the Stop of its own turn. The page that was open keeps its agent.
     */
    @Test
    fun anUnreadableAgentThatJoinsLaterCanBeStoppedInDetails() {
        native.records = native.records.filter { it.sender == claude.sender }
        open()
        composeRule.runOnIdle { checkNotNull(activity.detailsEntry {}).invoke() }
        await { activity.sessions?.read(claude.sender) != null && stops(claude) == 1 }
        val chip = composeRule.onNodeWithTag("$AGENT_OVERVIEW_CHIP_TAG_PREFIX.${codex.sender}")
        chip.assertDoesNotExist()

        native.failingSenders += codex.sender
        composeRule.runOnIdle { show(native.records + codexTurn) }
        await { native.failures > 1 && working.size == 2 }
        composeRule.waitForIdle()
        assertNull("its session must still be unread", activity.sessions?.read(codex.sender))
        assertEquals(1, stops(claude))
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

    /** Where [node] is in the window, which stays comparable while the sheet around it grows. */
    private fun onScreen(node: SemanticsNodeInteraction) = node.fetchSemanticsNode().boundsInWindow

    private fun block(agent: AgentHistoryRows) {
        val list = BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(agent.sender, false, 1L)))
        composeRule.runOnIdle {
            state.runtimeMirrors.blocks.install(list, accountRef = checkNotNull(state.activeAccountRef))
        }
        await { working.none { it.agentPubkeyHex == agent.sender } }
        composeRule.waitForIdle()
    }

    /**
     * Takes [agent] out of the roster, which stays [verified] or not. Its rows stay in the chat, and so does its turn,
     * which never ends.
     */
    private fun leave(
        agent: AgentHistoryRows,
        verified: Boolean = true,
    ) {
        composeRule.runOnIdle {
            controller.members = controller.members.filterNot { it.memberIdHex == agent.sender }
            controller.membersVerified = verified
        }
        settle()
        composeRule.waitForIdle()
    }

    private fun openMenu() {
        open()
        await { working.size == 2 && activity.sessions?.read(codex.sender) != null }
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        await { composeRule.onAllNodesWithContentDescription(stopText(codex)).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun openDetails(agent: String) {
        open()
        composeRule.runOnIdle { activity.show(agent) }
        await { activity.sessions?.read(agent) != null && stops(codex) == 1 }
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

    /** Makes [rows] the chat's history and its loaded messages. */
    private fun show(rows: List<TimelineMessageRecordFfi>) {
        native.records = rows
        controller.timeline =
            rows.map {
                TimelineMessage(it.messageIdHex, TimelineProjector.toAppMessageRecord(it), MessageStatus.Received, it)
            }
        if (::activity.isInitialized) activity.sessions?.refresh()
    }

    /** The composer's agent button and the activity sheet over one chat, as the conversation screen joins them. */
    private fun open(pinned: Boolean = true) {
        state = harness.appState("Claude", marmot(), mapOf(codex.sender to "Codex"))
        if (!pinned) {
            val withoutAgent = ComposerToolbarSettings(listOf(ComposerShortcut.More, ComposerShortcut.Camera))
            runBlocking { state.saveSetting(COMPOSER_TOOLBAR_SETTING, SettingScope.Device, withoutAgent).getOrThrow() }
        }
        controller =
            harness.controller(state, group = true, moreAgents = listOf(codex.sender), events = native::openEvents)
        show(native.records)
        composeRule.setContent { ShotsTheme(darkTheme = true, amoled = true) { Chat() } }
        composeRule.waitForIdle()
    }

    @Composable
    @Suppress("FunctionNaming")
    private fun Chat() {
        activity = rememberConversationAgentActivity(state, controller)
        ProvideConversationAgentSessions(activity) {
            working = rememberWorkingAgentTurns(controller, state)
            Box(Modifier.padding(top = 700.dp, start = 16.dp)) {
                ComposerWithAgentFiles(controller, activity, hasPendingAttachments = false) { selector, _ ->
                    selector?.invoke(Modifier, true) { true }
                }
            }
        }
        activity.ActivitySheet(state, readOnly = false)
    }

    private fun name(agent: AgentHistoryRows): String {
        val account = controller.conversationAccountRef
        return state.displayNameForAccount(account, agent.sender)
    }

    private fun stopText(agent: AgentHistoryRows) = "Stop ${name(agent)}"

    private fun stops(agent: AgentHistoryRows): Int {
        val nodes = composeRule.onAllNodesWithContentDescription(stopText(agent))
        return nodes.fetchSemanticsNodes().size
    }

    private fun menuStop(hex: String) = composeRule.onNodeWithTag("$AGENT_MENU_STOP_TAG_PREFIX.$hex")

    private fun detailsStop(agent: AgentHistoryRows) = composeRule.onNodeWithContentDescription(stopText(agent))

    /** The requests sent so far name the agents and rows of [turns], in that order. */
    private fun assertStopped(vararg turns: TimelineMessageRecordFfi) {
        if (turns.isNotEmpty()) await { published.size >= turns.size }
        val named = published.map { tags -> listOf("p", "e").map { key -> tags.first { it[0] == key }[1] } }
        assertEquals(turns.map { listOf(it.sender, it.messageIdHex) }, named)
    }

    /** Gives a request that should not exist time to leave. */
    private fun settle() {
        var steps = 0
        await { ++steps > SETTLE_STEPS }
    }

    /** Waits for [condition] while state writes, the main looper and the clock move on. */
    private fun await(condition: () -> Boolean) =
        composeRule.waitUntil(TIMEOUT_MS) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.mainClock.advanceTimeBy(STEP_MS)
            condition()
        }

    /** The fake timeline with an activity page over it, taking requests into [published]. */
    private fun marmot(): MarmotInterface {
        val timeline = native.marmot()
        val type = MarmotInterface::class.java
        val quiet =
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                when (method.name.substringBefore('-')) {
                    "messages" -> emptyList<Any>()
                    else -> method.invoke(timeline, *args.orEmpty())
                }
            } as MarmotInterface
        return object : MarmotInterface by quiet {
            override fun timelineMessages(
                accountRef: String,
                query: TimelineMessageQueryFfi,
            ): TimelinePageFfi = native.read(query)

            override suspend fun openConversationWindow(
                accountRef: String,
                groupIdHex: String,
                mode: ConversationOpenModeFfi,
                messageIdHex: String?,
                initialRows: UInt?,
                timeoutMs: UInt,
            ): ConversationWindowSubscription = throw MarmotKitException.ConversationWindowNotReady()

            override suspend fun subscribeTimelineMessages(
                accountRef: String,
                groupIdHex: String?,
                limit: UInt?,
            ): TimelineMessagesSubscription = ActivityPage.create(native)

            override suspend fun sendCustomEventWithClientToken(
                accountRef: String,
                groupIdHex: String,
                kind: ULong,
                tags: List<List<String>>,
                content: String,
                clientToken: String,
            ): LocalSendAcceptanceFfi {
                published += tags
                return LocalSendAcceptanceFfi(clientToken, "request-${published.size}")
            }
        }
    }

    /** The activity page MDK opens: the history as it was, with no later change. */
    private class ActivityPage private constructor() : TimelineMessagesSubscription(NoPointer) {
        private lateinit var page: TimelinePageFfi

        override fun snapshot(): TimelinePageFfi = page

        override suspend fun next(): TimelinePageFfi? = awaitCancellation()

        override fun close() = Unit

        companion object {
            /** Allocates the handle without its native constructor. */
            fun create(timeline: FakeAgentTimeline): ActivityPage {
                val unsafeClass = Class.forName("sun.misc.Unsafe")
                val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
                val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
                return (allocate.invoke(unsafe, ActivityPage::class.java) as ActivityPage).apply {
                    page = TimelinePageFfi(timeline.records, hasMoreBefore = false, hasMoreAfter = false)
                }
            }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 15_000L
        const val STEP_MS = 100L
        const val SETTLE_STEPS = 20
    }
}
