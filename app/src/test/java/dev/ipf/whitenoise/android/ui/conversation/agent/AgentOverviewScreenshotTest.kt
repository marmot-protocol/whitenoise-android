package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentNoticeKind
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.AgentRightHolders
import dev.ipf.whitenoise.android.core.agent.AgentSessionCommand
import dev.ipf.whitenoise.android.core.agent.AgentSessionRights
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures.VIEWER_ID
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** The agent sheet's overview, its no-session fallback and the entry that opens it, from a recorded Codex session. */
@Config(qualifiers = "w360dp-h1400dp-mdpi")
class AgentOverviewScreenshotTest : ShotsComposeV2Test() {
    /** A working agent whose viewer may prompt: settings, actions and commands; approval settings stay read-only. */
    @Test fun overviewLight() {
        val requests = record(overview(AgentStatus.Working, rights = PROMPT_ONLY), dark = false, "agent_overview_light")
        composeRule.onNodeWithText("Working").assertExists()
        composeRule.onNodeWithText("Can prompt: You, Alice").assertExists()
        composeRule.onNodeWithText("Sandbox").assertIsNotEnabled()
        composeRule.onNodeWithText("Reasoning effort").performSemanticsAction(SemanticsActions.OnClick)
        composeRule.onNodeWithText("medium").performClick()
        composeRule.onNodeWithText("New session").assertIsEnabled().performClick()
        assertEquals(
            listOf(
                AgentRequest.Set("effort", "medium", "Reasoning effort · medium"),
                AgentRequest.NewSession("New session"),
            ),
            requests,
        )
    }

    /** The same overview keeps its hierarchy and read-only settings in the dark theme. */
    @Test fun overviewDark() {
        record(overview(AgentStatus.Working, rights = PROMPT_ONLY), dark = true, "agent_overview_dark")
    }

    /** The overview keeps its order, values and read-only states in AMOLED, right-to-left, with a large font. */
    @Test fun overviewAmoledRtlLargeFont() {
        val overview = overview(AgentStatus.WaitingForYou, rights = PROMPT_ONLY)
        record(overview, dark = true, "agent_overview_amoled_rtl_large", rtlLarge = true)
        composeRule.onNodeWithText("Waiting for you").assertExists()
        composeRule.onNodeWithText("Sandbox").assertIsNotEnabled()
        composeRule.onNodeWithText("New session").assertIsEnabled()
        composeRule.onNodeWithText("/review [path]", substring = true).assertExists()
    }

    /** A viewer the agent lists for neither right sees every value, read-only, and the agent's last refusal. */
    @Test fun overviewReadOnlyLight() {
        val rights =
            AgentSessionRights(prompt = AgentRightHolders.Members(listOf(ALICE)), approve = PROMPT_ONLY.approve)
        val overview = overview(AgentStatus.Waiting, rights).copy(refusal = refusal())
        record(overview, dark = false, "agent_overview_read_only_light")
        composeRule.onNodeWithText("Waiting for an answer").assertExists()
        composeRule.onNodeWithText("Can prompt: Alice").assertExists()
        composeRule.onNodeWithText("Reasoning effort").assertIsNotEnabled()
        composeRule.onNodeWithText("New session").assertIsNotEnabled()
    }

    /** An admin can name the group after the session's title from Actions; one tap runs the rename once. */
    @Test fun renameLight() {
        var renames = 0
        val rename = AgentGroupRename("Fix the greeting", enabled = true) { renames++ }
        record(overview(AgentStatus.Idle, rights = PROMPT_ONLY), dark = false, "agent_overview_rename_light", rename)
        composeRule.onNodeWithText("Use as group name").assertIsEnabled().performClick()
        assertEquals(1, renames)
    }

    /** The rename row while another group change runs, in the dark theme. */
    @Test fun renameBusyDark() {
        val rename = AgentGroupRename("Fix the greeting", enabled = false) {}
        record(overview(AgentStatus.Idle, rights = PROMPT_ONLY), dark = true, "agent_overview_rename_busy_dark", rename)
        composeRule.onNodeWithText("Use as group name").assertIsNotEnabled()
    }

    /** An agent without a session item keeps the activity log under its old title, here at its empty state. */
    @Test fun noSessionLight() = recordNoSession(dark = false, "agent_overview_no_session_light")

    /** The no-session fallback in the dark theme. */
    @Test fun noSessionDark() = recordNoSession(dark = true, "agent_overview_no_session_dark")

    /** The top bar's agent entry and the Chat details row share the agents icon and name the agent. */
    @Test fun entryLight() = recordEntry(dark = false, "agent_entry_light")

    @Test fun entryDark() = recordEntry(dark = true, "agent_entry_dark")

    /** Multi-agent overview renders a compact chip switcher at the top instead of stacking every agent's section. */
    @Test fun overviewMultiAgentLight() {
        val codexOverview = overview(AgentStatus.Working, rights = PROMPT_ONLY)
        val all = listOf(codexOverview, claudeOverviewFor(codexOverview))
        var selected = codexOverview.agentPubkeyHex
        setContent(dark = false, rtlLarge = false) {
            var currentHex by remember { mutableStateOf(selected) }
            val shown = all.first { it.agentPubkeyHex == currentHex }
            WhiteNoiseSheetHeader("Agents in this chat", onClose = {})
            AgentOverviewLayout(onOpenActivity = {}) {
                AgentOverviewSwitcher(
                    overviews = all,
                    selectedHex = currentHex,
                    nameOf = { if (it == CLAUDE_HEX) "Claude Code" else "Codex" },
                    pictureOf = { null },
                    onSelect = {
                        currentHex = it
                        selected = it
                    },
                )
                AgentOverviewSection(
                    overview = shown,
                    people =
                        AgentOverviewPeople(
                            VIEWER_ID,
                            if (shown.agentPubkeyHex == CLAUDE_HEX) "Claude Code" else "Codex",
                            null,
                        ) { if (it == ALICE) "Alice" else it },
                    actions = AgentItemActions("Codex", enabled = true, onSend = {}),
                )
            }
        }
        composeRule.onNodeWithTag(AGENT_OVERVIEW_SWITCHER_TAG).assertExists()
        composeRule.onNodeWithText("Fix the greeting").assertExists()
        composeRule.onNodeWithText("Review pull request").assertDoesNotExist()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_overview_multi_light.png")
        composeRule.onNodeWithText("Claude Code").performClick()
        composeRule.onNodeWithText("Review pull request").assertExists()
        composeRule.onNodeWithText("Fix the greeting").assertDoesNotExist()
        assertEquals(CLAUDE_HEX, selected)
    }

    /** Selected agent persists across reordering, new sessions, and latches fallback when removed. */
    @Test fun selectedAgentPersistsAcrossNewAgentAndFallsBackWhenRemoved() {
        val codex = overview(AgentStatus.Working, rights = PROMPT_ONLY)
        val claude = claudeOverviewFor(codex)
        val third =
            claude.copy(
                session = claude.session.copy(rowId = "session-3", agentPubkeyHex = "dd".repeat(32)),
                body = claude.body.copy(title = "Triage bugs", label = "server"),
            )
        var overviews by mutableStateOf(listOf(codex, claude))
        var selectedHex by mutableStateOf<String?>(null)
        composeRule.setContent {
            val shown = visibleAgentOverviews(overviews, selectedHex)
            val displayed = shown.firstOrNull()?.agentPubkeyHex
            if (displayed != null && !displayed.equals(selectedHex, ignoreCase = true)) {
                SideEffect { selectedHex = displayed }
            }
        }
        composeRule.waitForIdle()
        // Initial display without preselection latches Codex, so reordering Claude first keeps Codex selected.
        assertEquals(codex.agentPubkeyHex, selectedHex)
        overviews = listOf(claude, codex)
        composeRule.waitForIdle()
        assertEquals(listOf(codex), visibleAgentOverviews(overviews, selectedHex))
        // Explicit switch to Claude survives a third agent joining, and removing Claude latches fallback (Codex).
        selectedHex = CLAUDE_HEX
        overviews = listOf(codex, claude, third)
        composeRule.waitForIdle()
        assertEquals(listOf(claude), visibleAgentOverviews(overviews, selectedHex))
        overviews = listOf(codex, third)
        composeRule.waitForIdle()
        assertEquals(codex.agentPubkeyHex, selectedHex)
        overviews = listOf(third, codex)
        composeRule.waitForIdle()
        assertEquals(listOf(codex), visibleAgentOverviews(overviews, selectedHex))
    }

    private fun claudeOverviewFor(codex: AgentOverview): AgentOverview =
        AgentOverview(
            session =
                codex.session.copy(
                    rowId = "session-claude",
                    agentPubkeyHex = CLAUDE_HEX,
                    harness = "claude-code",
                ),
            body =
                codex.body.copy(
                    title = "Review pull request",
                    harnessVersion = "2.1.0",
                    settings =
                        listOf(
                            AgentSessionSetting(
                                "model",
                                "Model",
                                "claude-sonnet-4-5",
                                listOf("claude-sonnet-4-5", "claude-opus-4-6"),
                            ),
                        ),
                    commands = emptyList(),
                ),
            status = AgentStatus.Idle,
        )

    /** Renders [overview] in the sheet's layout below its header and returns the requests its controls send. */
    private fun record(
        overview: AgentOverview,
        dark: Boolean,
        name: String,
        rename: AgentGroupRename? = null,
        rtlLarge: Boolean = false,
    ): List<AgentRequest> {
        val requests = mutableListOf<AgentRequest>()
        setContent(dark, rtlLarge) {
            WhiteNoiseSheetHeader("Codex agent", onClose = {})
            AgentOverviewLayout(onOpenActivity = {}) {
                AgentOverviewSection(
                    overview = overview,
                    people = AgentOverviewPeople(VIEWER_ID, "Codex", null) { if (it == ALICE) "Alice" else it },
                    actions = AgentItemActions("Codex", enabled = true, onSend = { requests += it }),
                    rename = rename,
                )
            }
        }
        if (rename != null) composeRule.onNodeWithText("Use as group name").performScrollTo()
        composeRule.onNodeWithText("Activity").assertIsEnabled()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")
        return requests
    }

    private fun recordNoSession(
        dark: Boolean,
        name: String,
    ) {
        setContent(dark) {
            WhiteNoiseSheetHeader("Agent activity", onClose = {})
            AgentActivityEmpty()
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    private fun recordEntry(
        dark: Boolean,
        name: String,
    ) {
        var opened = 0
        setContent(dark) {
            Row(Modifier.fillMaxWidth().padding(start = WhiteNoiseSpacing.FormField)) {
                Text("Build bot", Modifier.weight(1f).align(Alignment.CenterVertically))
                AgentActivityButton("Codex agent") { opened++ }
            }
            SettingsGroup { agentActivityDetailsRow("Codex agent") { opened++ } }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")
        composeRule.onNodeWithContentDescription("Codex agent").performClick()
        composeRule.onNodeWithText("Codex agent").performClick()
        composeRule.runOnIdle { assertEquals(2, opened) }
    }

    /** [rtlLarge] renders right-to-left at a large font scale on the AMOLED surface, like the transcript's RTL case. */
    private fun setContent(
        dark: Boolean,
        rtlLarge: Boolean = false,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            val direction = if (rtlLarge) LayoutDirection.Rtl else LayoutDirection.Ltr
            ShotsTheme(
                darkTheme = dark,
                amoled = rtlLarge,
                fontScale = if (rtlLarge) LARGE_FONT else 1f,
                rtl = direction == LayoutDirection.Rtl,
            ) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.width(360.dp).padding(vertical = WhiteNoiseSpacing.Related).testTag(TAG)) {
                        content()
                    }
                }
            }
        }
    }

    private fun overview(
        status: AgentStatus,
        rights: AgentSessionRights,
    ): AgentOverview {
        val session = recordedSession()
        val body = session.body as AgentItemBody.Session
        val settings =
            body.settings.map { if (it.id == "effort") it.copy(options = listOf("low", "medium", "high")) else it }
        val commands =
            listOf(
                AgentSessionCommand("review", "[path]", "Reviews the changes in a path"),
                AgentSessionCommand("status", "", null),
            )
        val shown = body.copy(settings = settings, title = "Fix the greeting", rights = rights, commands = commands)
        return AgentOverview(session.copy(body = shown), shown, status)
    }

    private fun recordedSession(): AgentItem {
        val rows = AgentRecordingFixtures.load("codex_approval_allowed")
        val row = rows.last { it.projected?.agentItem?.itemType == "session" }
        return requireNotNull(AgentItemReader.read(row.record, row.projected))
    }

    private fun refusal(): AgentItem =
        recordedSession().copy(
            rowId = "refusal",
            state = AgentItemState.Done,
            title = "Refused",
            text = "",
            body = AgentItemBody.Notice(AgentNoticeKind.Refused, durationMs = null, reason = "not_allowed"),
        )

    private companion object {
        const val TAG = "agent-overview"
        const val LARGE_FONT = 1.3f
        val ALICE = "33".repeat(32)
        val CLAUDE_HEX = "cc".repeat(32)
        val PROMPT_ONLY =
            AgentSessionRights(
                prompt = AgentRightHolders.Members(listOf(ALICE, VIEWER_ID)),
                approve = AgentRightHolders.Members(listOf(ALICE)),
            )
    }
}
