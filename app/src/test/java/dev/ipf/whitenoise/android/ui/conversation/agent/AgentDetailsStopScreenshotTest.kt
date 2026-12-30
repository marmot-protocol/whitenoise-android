package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.agent.AGENT_MODEL_SETTING_ID
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.AgentRightHolders
import dev.ipf.whitenoise.android.core.agent.AgentSessionRights
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures.VIEWER_ID
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** Agent details of a working agent: its Stop, short model names with the exact id, and words for permission values. */
@Config(qualifiers = "w360dp-h1200dp-mdpi")
class AgentDetailsStopScreenshotTest : ShotsComposeV2Test() {
    /** Stop sits beside the agent's name and sends one interrupt; the settings keep the exact values in view. */
    @Test fun workingAgentAmoled() {
        val sent = mutableListOf<AgentRequest>()
        showDetails(stop = AgentItemActions("Claude", enabled = true, onSend = { sent += it }))
        composeRule.onNodeWithText("Opus 4.6").assertExists()
        composeRule.onNodeWithText(OPUS).assertExists()
        composeRule.onNodeWithText("Allow file changes, else ask").assertExists()
        composeRule.onNodeWithText("acceptEdits").assertExists()
        capture("agent_details_stop_amoled")
        composeRule.onNodeWithContentDescription("Stop Claude").assertIsEnabled().performClick()
        assertEquals(listOf<AgentRequest>(AgentRequest.Interrupt("Stop")), sent)
    }

    /** The same details in the light theme. */
    @Test fun workingAgentLight() {
        showDetails(amoled = false, stop = AgentItemActions("Claude", enabled = true))
        capture("agent_details_stop_light")
    }

    /** Right-to-left with a large font, after a Stop that got no answer. */
    @Test fun unansweredStopAmoledRtlLargeFont() {
        showDetails(rtlLarge = true, stop = AgentItemActions("Claude", enabled = true, noResponse = true))
        composeRule.onNodeWithText("No response yet. Try again.").assertExists()
        composeRule.onNodeWithContentDescription("Stop Claude").assertIsEnabled()
        capture("agent_details_stop_retry_amoled_rtl_large")
    }

    /** While a Stop is on its way it cannot be sent again; an idle agent has none. */
    @Test fun pendingStopCannotBeSentTwice() {
        showDetails(stop = AgentItemActions("Claude", enabled = true, status = AgentRequestStatus.Sending))
        composeRule.onNodeWithContentDescription("Stop Claude").assertIsNotEnabled()
    }

    /** The agent's status says that a Stop is on its way, in place of Working. */
    @Test fun aPendingStopReadsStoppingAsTheStatus() {
        showDetails(stop = AgentItemActions("Claude", enabled = true, status = AgentRequestStatus.AwaitingAgent))
        composeRule.onNodeWithText("Stopping…").assertExists()
        composeRule.onNodeWithText("Working").assertDoesNotExist()
        capture("agent_details_stop_pending_amoled")
    }

    /** A turn that starts, is being stopped or ends moves no row below the agent's name, nor does a settled retry. */
    @Test fun aTurnAndItsStopMoveNoRowOfTheDetails() = assertDetailsStayPut(rtlLarge = false)

    /** The same with large text, where Stop has its own line. */
    @Test fun aTurnAndItsStopMoveNoRowOfTheDetailsRtlLargeFont() = assertDetailsStayPut(rtlLarge = true)

    /** With double font size Stop is below the agent's words and stays there, whichever line they end with. */
    @Test fun stopKeepsItsPlaceWhileItsLineChangesLargeFont() {
        val working = AgentItemActions("Claude", enabled = true)
        showDetails(stop = working, fontScale = 2f)
        val stop = { composeRule.onNodeWithContentDescription("Stop Claude").fetchSemanticsNode().boundsInWindow }
        val before = stop()
        val stopping = working.copy(status = AgentRequestStatus.Sending)
        for (next in listOf(stopping, working.copy(noResponse = true), working)) {
            shownStop = next
            composeRule.waitForIdle()
            assertEquals("$next", before, stop())
        }
    }

    private fun assertDetailsStayPut(rtlLarge: Boolean) {
        showDetails(stop = null, rtlLarge = rtlLarge)
        val rows = {
            listOf("Model", "Permission mode").map {
                composeRule.onNodeWithText(it).fetchSemanticsNode().boundsInRoot
            }
        }
        val rowsWith = { stop: AgentItemActions? ->
            shownStop = stop
            composeRule.waitForIdle()
            rows()
        }
        val idle = rows()
        val working = AgentItemActions("Claude", enabled = true)
        assertEquals("starting", idle, rowsWith(working))
        assertEquals("stopping", idle, rowsWith(working.copy(status = AgentRequestStatus.Sending)))
        assertEquals("ending", idle, rowsWith(null))
        assertEquals("settling", rowsWith(working.copy(noResponse = true)), rowsWith(null))
    }

    /** Without an open turn there is nothing to stop. */
    @Test fun idleAgentHasNoStop() {
        showDetails(stop = null)
        composeRule.onNodeWithText("Stop").assertDoesNotExist()
    }

    /** The list keeps the exact ids under the short names, and a choice sends the id the agent published. */
    @Test fun modelListShowsExactIdsAndSendsThem() {
        val sent = mutableListOf<AgentRequest>()
        showDetails(stop = null, onSend = { sent += it })
        composeRule.onNodeWithText("Model").performSemanticsAction(SemanticsActions.OnClick)
        capture("agent_details_models_amoled")
        composeRule.onNodeWithText("Sonnet 4.5").assertExists()
        composeRule.onNodeWithText(SONNET).performClick()
        assertEquals(listOf<AgentRequest>(AgentRequest.Set(AGENT_MODEL_SETTING_ID, SONNET, "Model · $SONNET")), sent)
    }

    /** Raw permission modes read as words with the value beneath; a mode the app does not know stays as sent. */
    @Test fun permissionModesReadAsWords() {
        val sent = mutableListOf<AgentRequest>()
        showDetails(stop = null, onSend = { sent += it })
        composeRule.onNodeWithText("Permission mode").performSemanticsAction(SemanticsActions.OnClick)
        capture("agent_details_permission_modes_amoled")
        composeRule.onNodeWithText("No checks, run everything").assertExists()
        composeRule.onNodeWithText("futureMode").assertExists()
        composeRule.onNodeWithText("Read and plan first").performClick()
        assertEquals(listOf<AgentRequest>(AgentRequest.Set("permission_mode", "plan", "Permission mode · plan")), sent)
    }

    /** Words the agent publishes for a permission keep its raw value beneath, in the row and in the list. */
    @Test fun publishedPermissionWordsKeepTheRawValue() {
        val labels = mapOf("acceptEdits" to "Edits on", "plan" to "Planning")
        showDetails(stop = null, settings = SETTINGS.map { it.copy(optionLabels = labels) })
        composeRule.onNodeWithText("Edits on").assertExists()
        composeRule.onNodeWithText("acceptEdits").assertExists()
        composeRule.onNodeWithText("Permission mode").performSemanticsAction(SemanticsActions.OnClick)
        composeRule.onNodeWithText("Planning").assertExists()
        composeRule.onNodeWithText("plan").assertExists()
    }

    /** The working line in the activity log has no Stop of its own: tapping it opens that agent's details. */
    @Test fun workingLineOpensDetails() {
        val opened = mutableListOf<String>()
        val sent = mutableListOf<AgentRequest>()
        val turn = session().copy(state = AgentItemState.Running, body = AgentItemBody.Turn(durationMs = null))
        composeRule.setContent {
            CompositionLocalProvider(LocalOpenAgentDetails provides { opened += it.agentPubkeyHex }) {
                ShotsTheme(darkTheme = true, amoled = true) {
                    AgentTurnLine(turn, AgentItemActions("Claude", enabled = true, onSend = { sent += it }))
                }
            }
        }
        composeRule.onNodeWithText("Stop").assertDoesNotExist()
        composeRule.onNodeWithText("Working").performClick()
        assertEquals(listOf(turn.agentPubkeyHex), opened)
        assertEquals(emptyList<AgentRequest>(), sent)
    }

    private var shownStop by mutableStateOf<AgentItemActions?>(null)

    /** Agent details of a Claude session that reports raw model ids and permission modes. */
    private fun showDetails(
        stop: AgentItemActions?,
        amoled: Boolean = true,
        rtlLarge: Boolean = false,
        fontScale: Float = if (rtlLarge) 1.5f else 1f,
        settings: List<AgentSessionSetting> = SETTINGS,
        onSend: (AgentRequest) -> Unit = {},
    ) {
        shownStop = stop
        val session = session()
        val body = (session.body as AgentItemBody.Session).copy(title = null, settings = settings, rights = EVERYONE)
        val overview = AgentOverview(session.copy(body = body), body, AgentStatus.Working)
        composeRule.setContent {
            ShotsTheme(darkTheme = amoled, amoled = amoled, fontScale = fontScale, rtl = rtlLarge) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.width(360.dp).padding(vertical = WhiteNoiseSpacing.Related).testTag(TAG)) {
                        WhiteNoiseSheetHeader("Claude agent", onClose = {})
                        AgentOverviewLayout(onOpenActivity = {}) {
                            AgentOverviewSection(
                                overview = overview,
                                people = AgentOverviewPeople(VIEWER_ID, "Claude", null) { it },
                                actions = AgentItemActions("Claude", enabled = true, onSend = onSend),
                                stop = shownStop,
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun capture(name: String) {
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    private fun session(): AgentItem {
        val row =
            AgentRecordingFixtures.load("codex_approval_allowed").last {
                it.projected?.agentItem?.itemType == "session"
            }
        return requireNotNull(AgentItemReader.read(row.record, row.projected))
    }

    private companion object {
        const val TAG = "agent-details"
        const val HARNESS = "claude-code"
        const val OPUS = "claude-opus-4-6"
        const val SONNET = "claude-sonnet-4-5-20250929"
        val EVERYONE = AgentSessionRights(AgentRightHolders.Everyone, AgentRightHolders.Everyone)
        val SETTINGS =
            listOf(
                AgentSessionSetting(AGENT_MODEL_SETTING_ID, "Model", OPUS, listOf(OPUS, SONNET, "my-local-model")),
                AgentSessionSetting(
                    "permission_mode",
                    "Permission mode",
                    "acceptEdits",
                    listOf("default", "plan", "acceptEdits", "auto", "dontAsk", "bypassPermissions", "futureMode"),
                    harness = HARNESS,
                ),
            )
    }
}
