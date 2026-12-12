package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Verifies blocked and unresolved kind-1201 agent senders cannot populate live conversation chrome (running/waiting
 * bar, subagent bar, composer stop, slash commands, composer selector, or agent overview) or expose interactive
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
        val timeline = AgentRecordingFixtures.load("codex_approval_allowed", events = 6)
        controller.timeline = timeline

        val waiting = mutableStateOf<List<AgentItem>>(emptyList())
        val working = mutableStateOf<List<AgentItem>>(emptyList())
        val subagents = mutableStateOf(AgentSubagentBar.None)
        composeRule.setContent {
            WhiteNoiseTheme {
                waiting.value = rememberAgentWaitingItems(controller, state)
                working.value = rememberWorkingAgentTurns(controller, state)
                subagents.value = rememberSubagentBar(controller, waiting.value)
                AgentRunningBar(
                    waiting = waiting.value,
                    working = working.value,
                    subagents = subagents.value,
                    controller = controller,
                    appState = state,
                    onReview = {},
                    onOpenSubagent = {},
                )
            }
        }
        composeRule.waitForIdle()
        assertEquals(emptyList<AgentItem>(), waiting.value)
        assertEquals(emptyList<AgentItem>(), working.value)
        assertEquals(0, composeRule.onAllNodes(hasTestTag(AGENT_NEEDS_YOU_TAG)).fetchSemanticsNodes().size)

        // Blocking the agent explicitly continues to suppress all live chrome.
        composeRule.runOnIdle {
            state.runtimeMirrors.blocks.install(
                BlockListSnapshotFfi(
                    revision = 1uL,
                    users = listOf(BlockedUserFfi(AgentRecordingFixtures.AGENT_ID, false, 1L)),
                ),
                accountRef = AgentTranscriptHarness.ACCOUNT_REF,
            )
        }
        composeRule.waitForIdle()
        assertEquals(emptyList<AgentItem>(), waiting.value)
        assertEquals(emptyList<AgentItem>(), working.value)
        assertEquals(0, composeRule.onAllNodes(hasTestTag(AGENT_NEEDS_YOU_TAG)).fetchSemanticsNodes().size)

        // Unblocking the agent restores the waiting approval row and open turn immediately.
        composeRule.runOnIdle {
            state.runtimeMirrors.blocks.install(
                BlockListSnapshotFfi(revision = 2uL, users = emptyList()),
                accountRef = AgentTranscriptHarness.ACCOUNT_REF,
            )
        }
        composeRule.waitUntil(5_000L) {
            waiting.value.isNotEmpty() && working.value.isNotEmpty()
        }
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
            accountRef = AgentTranscriptHarness.ACCOUNT_REF,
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
                accountRef = AgentTranscriptHarness.ACCOUNT_REF,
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
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/agent/AgentItemTimelineRow.kt",
            )
        guardedFiles.forEach { path ->
            assertTrue(
                "$path must check isBlockedOrUnresolved for kind-1201 senders",
                "isBlockedOrUnresolved(" in appModuleSource(path),
            )
        }
    }
}
