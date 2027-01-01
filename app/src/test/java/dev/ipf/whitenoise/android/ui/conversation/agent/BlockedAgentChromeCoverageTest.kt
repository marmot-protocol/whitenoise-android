package dev.ipf.whitenoise.android.ui.conversation.agent

import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Verifies blocked and unresolved kind-1201 agent senders cannot populate live conversation chrome (running/waiting
 * bar, subagent bar, menu Stop, slash commands, composer selector, or agent overview) or expose interactive
 * timeline approval controls, while unblocked agents surface normally once the block list resolves.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class BlockedAgentChromeCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val harness = AgentTranscriptHarness()
    private val tracked = mutableListOf<ConversationController>()

    @After
    fun tearDown() {
        tracked.forEach { runCatching { it.onCleared() } }
        tracked.clear()
    }

    /**
     * Waiting approvals, open turns, and subagent chrome stay empty while the block list is unbound or blocks the
     * agent sender, and reactively appear once an unblocked account-bound snapshot loads.
     */
    @Test
    fun blockedAndUnboundMirrorSuppressWaitingBarWorkingTurnsAndSubagentBar() {
        val state = harness.appState("Codex")
        // Reset the mirror to unbound so cold-start fail-closed behavior is exercised first.
        state.runtimeMirrors.blocks.stop()
        val controller = harness.controller(state, group = true).also { tracked += it }
        controller.timeline = AgentRecordingFixtures.load("codex_approval_allowed", events = 6)

        val waiting = mutableStateOf<List<AgentItem>>(emptyList())
        val working = mutableStateOf<List<AgentItem>>(emptyList())
        composeRule.setContent {
            WhiteNoiseTheme {
                waiting.value = rememberAgentWaitingItems(controller, state)
                working.value = rememberWorkingAgentTurns(controller, state)
                AgentRunningBar(waiting.value, controller, agentActivity = null, onReview = {})
            }
        }
        assertChromeSuppressed(waiting, working)

        // Blocking the agent explicitly continues to suppress all live chrome.
        composeRule.runOnIdle { installBlockList(state, revision = 1uL, blocked = AgentRecordingFixtures.AGENT_ID) }
        assertChromeSuppressed(waiting, working)

        // Unblocking the agent restores the waiting approval row and open turn immediately.
        composeRule.runOnIdle { installBlockList(state, revision = 2uL, blocked = null) }
        composeRule.waitUntil(5_000L) { waiting.value.isNotEmpty() && working.value.isNotEmpty() }
    }

    /** A blocked agent known in the roster seeds no Stop, slash commands or selector entry. */
    @Test
    fun blockedRosterAgentSeedsNoControls() {
        val native = FakeAgentTimeline(AgentRecordingFixtures.load("claude_approval_denied", events = 4))
        val state = harness.appState("Claude", native.marmot())
        installBlockList(state, revision = 1uL, blocked = AgentRecordingFixtures.AGENT_ID)
        val controller = harness.controller(state, group = true).also { tracked += it }
        var working = listOf<AgentItem>()
        var commands = listOf<dev.ipf.whitenoise.android.core.agent.AgentCommandSet>()
        var slots = listOf<AgentSelectorSlot>()
        var roster = listOf<String>()
        composeRule.setContent {
            CompositionLocalProvider(
                LocalKnownAgentAccounts provides KnownAgentAccounts.of(listOf(AgentRecordingFixtures.AGENT_ID)),
            ) {
                working = rememberWorkingAgentTurns(controller, state)
                commands = rememberAgentCommandSets(controller)
                roster = rememberRosterAgents(controller)
                slots = rememberAgentSelectorAgents(state, controller, roster)
            }
        }
        composeRule.mainClock.advanceTimeBy(1_000L)
        composeRule.waitForIdle()
        // The roster seed also names the chat's agents in the activity entry, so it leaves the blocked agent out.
        assertTrue(
            roster.isEmpty() && working.isEmpty() && commands.none { it.commands.isNotEmpty() } && slots.isEmpty(),
        )

        // Unblocking lets the roster seed the same controls.
        composeRule.runOnIdle { installBlockList(state, revision = 2uL, blocked = null) }
        composeRule.waitUntil(15_000L) {
            // Run the main looper and step the clock so the debounced reads the change asks for post their results.
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.mainClock.advanceTimeBy(100L)
            val hasCommands = commands.any { it.commands.isNotEmpty() }
            roster.isNotEmpty() && working.isNotEmpty() && hasCommands && slots.isNotEmpty()
        }
    }

    private fun assertChromeSuppressed(
        waiting: androidx.compose.runtime.State<List<AgentItem>>,
        working: androidx.compose.runtime.State<List<AgentItem>>,
    ) {
        composeRule.waitForIdle()
        assertEquals(emptyList<AgentItem>(), waiting.value)
        assertEquals(emptyList<AgentItem>(), working.value)
        assertEquals(0, composeRule.onAllNodes(hasTestTag(AGENT_NEEDS_YOU_TAG)).fetchSemanticsNodes().size)
    }

    private fun installBlockList(
        state: dev.ipf.whitenoise.android.state.WhiteNoiseAppState,
        revision: ULong,
        blocked: String?,
    ) {
        val users = blocked?.let { listOf(BlockedUserFfi(it, false, 1L)) }.orEmpty()
        state.runtimeMirrors.blocks.install(
            BlockListSnapshotFfi(revision = revision, users = users),
            accountRef = checkNotNull(state.activeAccountRef),
        )
    }

    /** A blocked agent's waiting approval timeline card forces read-only controls even when the chat is writable. */
    @Test
    fun blockedAgentTimelineApprovalCardForcesReadOnlyControls() {
        val state = harness.appState("Codex")
        state.runtimeMirrors.blocks.install(
            BlockListSnapshotFfi(
                revision = 1uL,
                users = listOf(BlockedUserFfi(AgentRecordingFixtures.AGENT_ID, false, 1L)),
            ),
            accountRef = checkNotNull(state.activeAccountRef),
        )
        val controller = harness.controller(state, group = true).also { tracked += it }
        val timeline = AgentRecordingFixtures.load("codex_approval_allowed", events = 6)
        val approval =
            timeline
                .mapNotNull { row -> row.projected?.let { AgentItemReader.read(row.record, it) } }
                .first { it.body is dev.ipf.whitenoise.android.core.agent.AgentItemBody.Approval }

        composeRule.setContent {
            WhiteNoiseTheme {
                AgentItemTimelineRow(
                    agentItem = approval,
                    controller = controller,
                    appState = state,
                    context = AgentItemRowContext(showSenderName = true, readOnly = false, showSenderAvatar = true),
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Allow once").assertDoesNotExist()

        composeRule.runOnIdle {
            state.runtimeMirrors.blocks.install(
                BlockListSnapshotFfi(revision = 2uL, users = emptyList()),
                accountRef = checkNotNull(state.activeAccountRef),
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Allow once").assertExists()
    }

    /** Every kind-1201 conversation chrome and timeline-control owner stays wired to fail-closed block filtering. */
    @Test
    fun allAgentChromeAndControlOwnersFilterBlockedOrUnresolvedSenders() {
        val guardedFiles =
            listOf(
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentRunningBar.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentSubagentBar.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentComposerStop.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentSessionCommands.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentSelectorLoader.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentOverviewLoader.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentRosterAgents.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentItemTimelineRow.kt",
                "src/main/java/dev/ipf/whitenoise/android/state/AgentMessageTargetSend.kt",
            )
        guardedFiles.forEach { path ->
            assertTrue(
                "$path must check isBlockedOrUnresolved for kind-1201 senders",
                "isBlockedOrUnresolved(" in appModuleSource(path),
            )
        }
    }

    /** The chat's agent reads, on screen and while it opens, take their agents from the shared block filter. */
    @Test
    fun agentReadsUseTheSharedBlockFilter() {
        val directory = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent"
        val filter = appModuleSource("$directory/AgentRosterAgents.kt").functionBody("allowedAgents")
        assertTrue("allowedAgents must drop blocked senders", "isBlockedOrUnresolved(" in filter)
        for (file in listOf("ConversationAgentSessions.kt", "AgentOpeningReads.kt", "AgentOverviewsLoading.kt")) {
            assertTrue("$file must use allowedAgents", "allowedAgents(" in appModuleSource("$directory/$file"))
        }
        val chosen = appModuleSource("$directory/AgentOverviewSelection.kt").functionBody("agentOverviewSelection")
        assertTrue("agentOverviewSelection must use allowedAgents", "allowedAgents(" in chosen)
        for (file in listOf("AgentActivitySheet.kt", "AgentOverview.kt")) {
            val source = appModuleSource("$directory/$file")
            assertTrue("$file must use agentOverviewSelection", ".agentOverviewSelection(" in source)
        }
    }

    /** The saved target and the picker apply the same block and membership checks as Send. */
    @Test
    fun agentMentionControlsUseTheSharedEligibilityCheck() {
        val directory = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent"
        for (file in listOf("AgentMessageTarget.kt", "AgentComposerSelector.kt")) {
            val source = appModuleSource("$directory/$file")
            assertTrue("$file must apply the send target guard", "eligibleControllerTargetHex(" in source)
        }
    }
}
