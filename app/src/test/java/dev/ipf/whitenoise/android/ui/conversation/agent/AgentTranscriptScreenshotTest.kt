package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.conversation.AgentTranscriptRows
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Real recorded agent sessions drawn by the production transcript row, beside the agent's own
 * message bubbles. Each scene loads a marmot-agents recording as the rows MDK projects and renders
 * the chat and the activity details through their production composables.
 */
@Config(qualifiers = "w360dp-h1400dp-mdpi")
class AgentTranscriptScreenshotTest : ShotsComposeV2Test() {
    @get:Rule val clock = ShotsClockRule()
    private val harness = AgentTranscriptHarness()

    /** A mid-turn approval waits in chat, and neither the chat nor the activity log's working line has a Stop. */
    @Test fun approvalWaitsMidTurnAmoled() {
        val scene = scene("codex_approval_allowed", agentName = "Codex", events = 6, prompt = RUN_PROMPT)
        render(scene, amoled = true)
        composeRule.onNodeWithText("/usr/bin/zsh -lc 'python3 greet.py'").assertExists()
        composeRule.onNodeWithText("Allow once").assertIsEnabled()
        composeRule.onNodeWithText("Working").assertDoesNotExist()
        composeRule.onNodeWithText("Stop").assertDoesNotExist()
        capture("agent_transcript_approval_amoled")
        composeRule.onNodeWithContentDescription("Codex agent").performClick()
        composeRule.onNodeWithText("Working").assertExists()
        composeRule.onNodeWithText("Stop").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Close").performClick()
        composeRule.onNodeWithText("Allow once").assertIsEnabled()
    }

    /** A finished turn shows only the conversation, keeping its work, duration and answered approval out of chat. */
    @Test fun finishedTurnShowsOnlyConversationAmoled() {
        val scene = scene("codex_approval_allowed", agentName = "Codex", prompt = RUN_PROMPT)
        render(scene, amoled = true)
        composeRule.onNodeWithText("It printed:", substring = true).assertExists()
        composeRule.onNodeWithText("Worked for", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Answered: Allow once").assertDoesNotExist()
        composeRule.onNodeWithText("Ran a command").assertDoesNotExist()
        capture("agent_transcript_finished_amoled")
    }

    /** Agent activity opens and closes from a chat that has no loaded agent items. */
    @Test fun activityOpensFromAChatWithoutLoadedAgentItems() {
        val scene = scene("codex_approval_allowed", agentName = "Codex", events = 0, prompt = RUN_PROMPT)
        render(scene, amoled = true)
        composeRule.onNodeWithText(RUN_PROMPT).assertExists()
        composeRule.onNodeWithText("Agent activity").performClick()
        composeRule.onNodeWithContentDescription("Close").assertExists()
        composeRule.onNodeWithContentDescription("Close").performClick()
        composeRule.onNodeWithText(RUN_PROMPT).assertExists()
    }

    /** Completed work in activity expands a command to its recorded output. */
    @Test fun completedWorkOpensToTheCommandOutputAmoled() {
        val scene = scene("codex_approval_allowed", agentName = "Codex", prompt = RUN_PROMPT)
        render(scene, amoled = true, activity = true)
        composeRule.onNodeWithText("Ran a command").performClick()
        composeRule.onNodeWithText("Hello, world", substring = true).assertExists()
        capture("agent_transcript_activity_amoled")
    }

    /** The question card's Send answer stays disabled until an option is chosen. */
    @Test fun questionCardSendsOnlyWhenAnsweredLight() {
        val scene = scene("claude_question", agentName = "Claude", events = 3, prompt = "Which greeting should we use?")
        render(scene, amoled = false)
        composeRule.onNodeWithText("Send answer").assertIsNotEnabled()
        composeRule.onNodeWithText("Hello").performClick()
        composeRule.onNodeWithText("Send answer").assertIsEnabled()
        capture("agent_transcript_question_light")
    }

    /** A file edit in activity expands to its diff in the dark theme. */
    @Test fun fileEditOpensToItsDiffDark() {
        val scene = scene("claude_file_edit", agentName = "Claude", prompt = "Make greet() end with a bang")
        render(scene, amoled = false, dark = true, activity = true)
        composeRule.onNodeWithText("Edited a file").performClick()
        capture("agent_transcript_file_edit_dark")
    }

    @Test fun failedCommandInGroupRtlLargeFont() {
        val scene =
            scene("claude_failing_command", agentName = "Claude", prompt = "Run the tests", group = true)
        render(scene, amoled = true, rtlLarge = true)
        capture("agent_transcript_failed_group_rtl_large")
    }

    /** The plan opens from activity beside the answered question in the light theme. */
    @Test fun planAndAnsweredQuestionLight() {
        val scene = scene("codex_plan_mode", agentName = "Codex", prompt = "Plan a farewell(name) function")
        render(scene, amoled = false, activity = true)
        composeRule.onNodeWithText("Plan").performClick()
        capture("agent_transcript_plan_light")
    }

    private class Scene(
        val rows: List<TimelineMessage>,
        val appState: WhiteNoiseAppState,
        val controller: ConversationController,
    )

    private fun scene(
        recording: String,
        agentName: String,
        events: Int = Int.MAX_VALUE,
        prompt: String? = null,
        group: Boolean = false,
    ): Scene {
        val rows = AgentRecordingFixtures.load(recording, events = events, prompt = prompt)
        val appState = harness.appState(agentName)
        val controller = harness.controller(appState, group)
        return Scene(rows, appState, controller)
    }

    private fun render(
        scene: Scene,
        amoled: Boolean,
        dark: Boolean = amoled,
        rtlLarge: Boolean = false,
        activity: Boolean = false,
    ) {
        composeRule.setContent {
            val direction = if (rtlLarge) LayoutDirection.Rtl else LayoutDirection.Ltr
            val fontScale = if (rtlLarge) LARGE_FONT else 1f
            ShotsTheme(
                darkTheme = dark,
                amoled = amoled,
                fontScale = fontScale,
                rtl = direction == LayoutDirection.Rtl,
            ) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Transcript(scene, activity)
                }
            }
        }
        composeRule.waitForIdle()
    }

    @Composable
    private fun Transcript(
        scene: Scene,
        activity: Boolean,
    ) {
        val rows = remember(scene) { AgentRecordingFixtures.activityRows(scene.rows) }
        var activityOpen by remember { mutableStateOf(false) }
        CompositionLocalProvider(LocalAgentRequestProgress provides rememberAgentRequestProgress(scene.controller)) {
            Column(Modifier.width(360.dp).padding(vertical = 8.dp).testTag(TAG)) {
                if (activity) {
                    WhiteNoiseSheetHeader(stringResource(R.string.agent_activity), onClose = {})
                    AgentActivityList(rows, scene.appState, scene.controller, readOnly = false)
                } else {
                    if (rows.isEmpty()) {
                        SettingsGroup { agentActivityDetailsRow(null) { activityOpen = true } }
                    } else {
                        AgentActivityButton("Codex agent") { activityOpen = true }
                    }
                    AgentTranscriptRows(scene.rows, scene.appState, scene.controller)
                }
            }
            if (activityOpen) {
                AgentActivitySheet(stringResource(R.string.agent_activity), onClose = { activityOpen = false }) {
                    AgentActivityList(rows, scene.appState, scene.controller, readOnly = false)
                }
            }
        }
    }

    private fun capture(name: String) {
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    private companion object {
        const val TAG = "agent-transcript"
        const val LARGE_FONT = 1.3f
        const val RUN_PROMPT = "Run greet.py and tell me what it prints"
    }
}
