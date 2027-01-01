package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures.VIEWER_ID
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * The overview opened from Agent details for an agent that is still in the chat but whose session is missing or cannot
 * be read: it stays on the agent, unavailable, with Retry, the switcher to the other agents and Activity, rather than
 * showing another agent's settings.
 */
@Config(qualifiers = "w360dp-h1400dp-mdpi")
class AgentOverviewPinnedScreenshotTest : ShotsComposeV2Test() {
    private var retries = 0

    /** Retry reads the agents again, and only an explicit switch shows another agent's settings. */
    @Test fun pinnedAgentWithoutASessionLight() {
        val codex = codexOverview()
        render(listOf(codex), dark = false)
        composeRule.onNodeWithTag("$AGENT_OVERVIEW_CHIP_TAG_PREFIX.$CLAUDE_HEX").assertIsSelected()
        composeRule.onNodeWithText("No active session").assertExists()
        composeRule.onNodeWithText("Fix the greeting").assertDoesNotExist()
        composeRule
            .onNodeWithTag(TAG)
            .captureRoboImage("src/test/snapshots/agent_overview_pinned_unavailable_light.png")

        composeRule.onNodeWithTag(AGENT_OVERVIEW_RETRY_TAG).performClick()
        assertEquals(1, retries)
        composeRule.onNodeWithText("No active session").assertExists()

        composeRule.onNodeWithTag("$AGENT_OVERVIEW_CHIP_TAG_PREFIX.${codex.agentPubkeyHex}").performClick()
        composeRule.onNodeWithText("Fix the greeting").assertExists()
        composeRule.onNodeWithText("No active session").assertDoesNotExist()
    }

    /** The same state in AMOLED, right to left, with a large font. */
    @Test fun pinnedAgentWithoutASessionAmoledRtlLarge() {
        render(listOf(codexOverview()), dark = true, rtlLarge = true)
        composeRule
            .onNodeWithTag(TAG)
            .captureRoboImage("src/test/snapshots/agent_overview_pinned_unavailable_amoled_rtl_large.png")
    }

    /** Draws the sheet as it resolves Claude, pinned from its Agent details, among [overviews]. */
    private fun render(
        overviews: List<AgentOverview>,
        dark: Boolean,
        rtlLarge: Boolean = false,
    ) {
        var selectedHex by mutableStateOf(CLAUDE_HEX)
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = rtlLarge, fontScale = if (rtlLarge) 1.3f else 1f, rtl = rtlLarge) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.width(360.dp).padding(vertical = WhiteNoiseSpacing.Related).testTag(TAG)) {
                        WhiteNoiseSheetHeader("Agents in this chat", onClose = {})
                        val selection = resolveAgentOverviewSelection(overviews, selectedHex)
                        val nameOf: (String) -> String = { if (it == CLAUDE_HEX) "Claude Code" else "Codex" }
                        AgentOverviewLayout(onOpenActivity = {}) {
                            val missing = selection as? AgentOverviewSelection.Unavailable
                            val unavailable = listOfNotNull(missing?.agentPubkeyHex)
                            val shown = selection?.agentPubkeyHex
                            AgentOverviewSwitcher(overviews, shown, nameOf, { null }, { selectedHex = it }, unavailable)
                            when (selection) {
                                is AgentOverviewSelection.Overview -> {
                                    val hex = selection.agentPubkeyHex
                                    val people = AgentOverviewPeople(VIEWER_ID, nameOf(hex), null) { it }
                                    val actions = AgentItemActions(nameOf(hex), enabled = false, onSend = {})
                                    AgentOverviewSection(selection.overview, people, actions)
                                }
                                is AgentOverviewSelection.Unavailable ->
                                    AgentOverviewUnavailableSection(CLAUDE_HEX, "Claude Code", null) { retries++ }
                                null -> Unit
                            }
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun codexOverview(): AgentOverview {
        val rows = AgentRecordingFixtures.load("codex_approval_allowed")
        val row = rows.last { it.projected?.agentItem?.itemType == "session" }
        val session: AgentItem = requireNotNull(AgentItemReader.read(row.record, row.projected))
        val body = (session.body as AgentItemBody.Session).copy(title = "Fix the greeting")
        return AgentOverview(session.copy(body = body), body, AgentStatus.Idle)
    }

    private companion object {
        const val TAG = "agent-overview-pinned"
        val CLAUDE_HEX = "cc".repeat(32)
    }
}
