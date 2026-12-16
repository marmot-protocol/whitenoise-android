package dev.ipf.whitenoise.android.ui.conversation.agent

import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.core.agent.AgentCommandSet
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures.AGENT_ID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The composer's agent controls find a known agent in the roster when none of its rows are loaded, and a failed native
 * read of the agents' sessions or turns keeps what the controls last showed until a retry succeeds.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class AgentChromeRosterReadTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val harness = AgentTranscriptHarness()
    private val tracked = mutableListOf<ConversationController>()

    /** A session with slash commands, its running turn and a waiting approval. */
    private val rows = AgentRecordingFixtures.load("claude_approval_denied", events = 4)

    /** Clears every controller the test made. */
    @After
    fun tearDown() {
        tracked.forEach { runCatching { it.onCleared() } }
        tracked.clear()
    }

    /** With none of its rows loaded, a known roster agent gets its Stop, slash commands and selector entry. */
    @Test
    fun knownRosterAgentWithoutLoadedRowsGetsItsControls() {
        val native = FakeAgentTimeline(rows)
        val state = harness.appState("Claude", native.marmot())
        val controller = harness.controller(state, group = true).also { tracked += it }
        val known = mutableStateOf(KnownAgentAccounts.None)
        var working = emptyList<AgentItem>()
        var commands = emptyList<AgentCommandSet>()
        var slots = emptyList<AgentSelectorSlot>()
        composeRule.setContent {
            CompositionLocalProvider(LocalKnownAgentAccounts provides known.value) {
                working = rememberWorkingAgentTurns(controller, state)
                commands = rememberAgentCommandSets(controller)
                slots = rememberAgentSelectorAgents(state, controller, rememberRosterAgents(controller))
            }
        }
        composeRule.waitForIdle()
        assertTrue(working.isEmpty() && commands.isEmpty() && slots.isEmpty())

        composeRule.runOnIdle { known.value = KnownAgentAccounts.of(listOf(AGENT_ID)) }
        awaitReads {
            working.isNotEmpty() && commands.any { it.commands.isNotEmpty() } && slots.singleOrNull()?.agent != null
        }
        assertEquals(listOf(AGENT_ID), working.map { it.agentPubkeyHex })
        assertEquals(listOf(AGENT_ID), commands.map { it.agentPubkeyHex })
        assertEquals(AGENT_ID, slots.single().pubkeyHex)
    }

    /** The entry lists the agents seen in the rows, then the roster's known agents and the picked target, once each. */
    @Test
    fun entryAgentsAddRosterAgentsAndTarget() {
        val state = harness.appState("Claude")
        val controller = harness.controller(state, group = true).also { tracked += it }
        val seen = "aa".repeat(32)
        val target = "bb".repeat(32)
        val activity =
            ConversationAgentActivity(
                controller = controller,
                showShortcut = false,
                agents = mutableStateOf(listOf(seen)),
                rosterAgents = mutableStateOf(listOf(AGENT_ID, seen)),
                open = mutableStateOf(false),
                logOpen = mutableStateOf(false),
                threadPath = mutableStateOf(emptyList()),
                requestProgress = AgentRequestProgress(),
                messageTarget = AgentMessageTarget(TargetAgent(target, "npub-target")),
            )

        assertEquals(listOf(seen, AGENT_ID, target), activity.knownAgents)
    }

    /** Only threads opened during the same sheet visit retain the agent picked in More settings. */
    @Test
    fun reopeningOnAThreadDoesNotReuseTheClosedSheetsPin() {
        val state = harness.appState("Claude")
        val controller = harness.controller(state, group = true).also { tracked += it }
        val open = mutableStateOf(false)
        val logOpen = mutableStateOf(false)
        val threadPath = mutableStateOf(emptyList<String>())
        val selected = mutableStateOf<String?>(null)
        val pinned = mutableStateOf(false)
        val activity =
            ConversationAgentActivity(
                controller = controller,
                showShortcut = false,
                agents = mutableStateOf(listOf(AGENT_ID)),
                rosterAgents = mutableStateOf(emptyList()),
                open = open,
                logOpen = logOpen,
                threadPath = threadPath,
                selectedAgent = selected,
                pinned = pinned,
                requestProgress = AgentRequestProgress(),
            )

        activity.show(AGENT_ID)
        activity.showThread("nested")
        assertTrue(pinned.value)
        assertEquals(AGENT_ID, selected.value)
        assertEquals(listOf("nested"), threadPath.value)

        activity.close()
        assertFalse(open.value)
        assertFalse(logOpen.value)
        activity.showThread("from-transcript")
        assertTrue(open.value)
        assertTrue(logOpen.value)
        assertEquals(listOf("from-transcript"), threadPath.value)
        assertFalse(pinned.value)
        assertNull(selected.value)
    }

    /** A failed latest-turn read keeps the Stop for a turn whose row is not loaded, and a later read replaces it. */
    @Test
    fun failedTurnReadKeepsStop() {
        val native = FakeAgentTimeline(rows)
        val state = harness.appState("Claude", native.marmot())
        val controller = harness.controller(state, group = true).also { tracked += it }
        var working = emptyList<AgentItem>()
        composeRule.setContent {
            CompositionLocalProvider(LocalKnownAgentAccounts provides KnownAgentAccounts.of(listOf(AGENT_ID))) {
                working = rememberWorkingAgentTurns(controller, state)
            }
        }
        awaitReads { working.isNotEmpty() }

        // Loading the agent's other rows asks for a read, which fails, and so does its retry.
        native.failing = true
        composeRule.runOnIdle { controller.timeline = rows.withoutTurn() }
        awaitReads { native.failures > 1 }
        composeRule.waitForIdle()
        assertEquals(listOf(AGENT_ID), working.map { it.agentPubkeyHex })

        // The retry reads the turn as finished, so the Stop goes.
        native.records = AgentRecordingFixtures.load("claude_approval_denied").mapNotNull { it.projected }
        native.failing = false
        awaitReads { working.isEmpty() }
    }

    /** A failed session read keeps the waiting approval's controls when the session row is not loaded. */
    @Test
    fun failedSessionReadKeepsWaitingControls() {
        val native = FakeAgentTimeline(rows)
        val state = harness.appState("Claude", native.marmot())
        val controller = harness.controller(state, group = true).also { tracked += it }
        controller.timeline = rows.withoutSession()
        var waiting = emptyList<AgentItem>()
        composeRule.setContent { waiting = rememberAgentWaitingItems(controller, state) }
        awaitReads { waiting.isNotEmpty() }

        // A new version of the approval asks for a read, which fails.
        native.failing = true
        composeRule.runOnIdle { controller.timeline = rows.withoutSession().withApprovalVersion(2uL) }
        awaitReads { native.failures > 1 && waiting.singleOrNull()?.version == 2L }
        composeRule.waitForIdle()
        assertEquals(2L, waiting.single().version)
    }

    /**
     * Before any read succeeds, the loaded session still gives a waiting approval its controls; without it they appear
     * once a retry succeeds.
     */
    @Test
    fun failedFirstSessionReadUsesLoadedRowsAndRetries() {
        val native = FakeAgentTimeline(rows).apply { failing = true }
        val state = harness.appState("Claude", native.marmot())
        val loaded = harness.controller(state, group = true).also { tracked += it }
        loaded.timeline = rows
        val unloaded = harness.controller(state, group = true).also { tracked += it }
        unloaded.timeline = rows.withoutSession()
        var withSession = emptyList<AgentItem>()
        var withoutSession = emptyList<AgentItem>()
        composeRule.setContent {
            withSession = rememberAgentWaitingItems(loaded, state)
            withoutSession = rememberAgentWaitingItems(unloaded, state)
        }
        awaitReads { native.failures > 1 && withSession.isNotEmpty() }
        assertTrue(withoutSession.isEmpty())

        native.failing = false
        awaitReads { withoutSession.isNotEmpty() }
    }

    /**
     * Waits for [condition] while applying state writes, running the main looper and stepping the clock, so a read that
     * a state change asks for runs its debounce or retry delay and posts its result.
     */
    private fun awaitReads(condition: () -> Boolean) =
        composeRule.waitUntil(TIMEOUT_MS) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.mainClock.advanceTimeBy(STEP_MS)
            condition()
        }

    /** These rows without the session row, as when it sits outside the loaded window. */
    private fun List<TimelineMessage>.withoutSession() = filterNot { it.projected?.agentItem?.itemType == "session" }

    /** These rows with the approval at [version]. */
    private fun List<TimelineMessage>.withApprovalVersion(version: ULong) =
        map { row ->
            val item = row.projected?.agentItem?.takeIf { it.itemType == "approval" } ?: return@map row
            row.copy(projected = row.projected?.copy(agentItem = item.copy(version = version)))
        }

    /** These rows without the turn row, as when it sits outside the loaded window. */
    private fun List<TimelineMessage>.withoutTurn() = filterNot { it.projected?.agentItem?.itemType == "turn" }

    private companion object {
        const val TIMEOUT_MS = 15_000L
        const val STEP_MS = 100L
    }
}
