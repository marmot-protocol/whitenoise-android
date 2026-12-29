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
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Dp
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
import dev.ipf.whitenoise.android.core.agent.AgentSessionAction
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    /** A joined group session (session == null) enables settings with option_labels while gating own actions. */
    @Test fun overviewJoinedSessionSettingsLight() {
        val everyone = AgentSessionRights(AgentRightHolders.Everyone, AgentRightHolders.Everyone)
        val base = overview(AgentStatus.Idle, rights = everyone)
        val settings =
            listOf(
                AgentSessionSetting(
                    id = "answers",
                    label = "Answers in this group",
                    value = "mentions",
                    options = listOf("mentions", "every_message"),
                    optionLabels = mapOf("mentions" to "Only when mentioned", "every_message" to "Every message"),
                ),
                AgentSessionSetting(
                    id = "activity",
                    label = "Activity sent",
                    value = "limited",
                    options = listOf("full", "limited", "none"),
                    optionLabels = mapOf("full" to "Everything", "limited" to "Status only", "none" to "Nothing"),
                ),
            )
        val joinedBody =
            base.body.copy(
                title = null,
                settings = settings,
                actions = listOf(AgentSessionAction("compact", "Compact", null)),
                commands = emptyList(),
            )
        val joined =
            AgentOverview(
                session = base.session.copy(state = AgentItemState.Done, session = null, body = joinedBody),
                body = joinedBody,
                status = AgentStatus.Idle,
            )
        val requests = record(joined, dark = false, "agent_overview_joined_settings_light")
        composeRule.onNodeWithText("Only when mentioned").assertExists()
        composeRule.onNodeWithText("Status only").assertExists()
        composeRule.onNodeWithText("Compact").assertIsNotEnabled()
        composeRule
            .onNodeWithText("Answers in this group")
            .assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick)
        composeRule.onNodeWithText("Every message").performClick()
        assertEquals(
            listOf(AgentRequest.Set("answers", "every_message", "Answers in this group · Every message")),
            requests,
        )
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

    /**
     * Narrow RTL at 200% font scale with the last long-named chip selected: the selected chip is brought into view on
     * first display, bounded to the usable width with an ellipsis, and keeps its full name accessible in semantics.
     */
    @Test
    @Config(qualifiers = "w320dp-h1400dp-mdpi")
    fun overviewMultiAgentNarrowRtlLargeFont() {
        val base = overview(AgentStatus.Working, rights = PROMPT_ONLY)
        val first = base.copy(body = base.body.copy(title = "Fix the greeting", label = "workstation"))
        val second =
            claudeOverviewFor(base).let { claude ->
                claude.copy(body = claude.body.copy(title = "Review pull request", label = "eu-west"))
            }
        val third = geminiOverviewFor(base)
        val names =
            mapOf(
                first.agentPubkeyHex to "Codex Infrastructure Automation Agent",
                second.agentPubkeyHex to "Claude Code Security Reviewer",
                third.agentPubkeyHex to "Gemini Release Verification Assistant",
            )
        val lastFullLabel = "Gemini Release Verification Assistant · production-cluster"
        setContent(dark = false, rtl = true, fontScale = DOUBLE_FONT, width = 320.dp) {
            WhiteNoiseSheetHeader("Agents in this chat", onClose = {})
            AgentOverviewLayout(onOpenActivity = {}) {
                AgentOverviewSwitcher(listOf(first, second, third), GEMINI_HEX, names::getValue, { null }, {})
                AgentOverviewSection(
                    overview = third,
                    people =
                        AgentOverviewPeople(VIEWER_ID, names.getValue(GEMINI_HEX), null) {
                            if (it == ALICE) "Alice" else it
                        },
                    actions = AgentItemActions(names.getValue(GEMINI_HEX), enabled = true, onSend = {}),
                )
            }
        }
        composeRule.waitForIdle()
        val switcherBounds = composeRule.onNodeWithTag(AGENT_OVERVIEW_SWITCHER_TAG).fetchSemanticsNode().boundsInRoot
        val lastChip = composeRule.onNodeWithTag("$AGENT_OVERVIEW_CHIP_TAG_PREFIX.$GEMINI_HEX")
        lastChip.assertIsSelected().assertContentDescriptionEquals(lastFullLabel)
        val chipBounds = lastChip.fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Selected last chip must be visible inside switcher bounds ($chipBounds vs $switcherBounds)",
            chipBounds.left >= switcherBounds.left && chipBounds.right <= switcherBounds.right,
        )
        val insetPx = with(composeRule.density) { (WhiteNoiseSpacing.SettingsSectionInset * 2).toPx() }
        val usableWidthPx = switcherBounds.width - insetPx
        assertTrue(
            "Chip width (${chipBounds.width}) must stay bounded to usable width ($usableWidthPx)",
            chipBounds.width <= usableWidthPx + 1f,
        )
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNode(
                hasText(lastFullLabel) and hasAnyAncestor(hasTestTag("$AGENT_OVERVIEW_CHIP_TAG_PREFIX.$GEMINI_HEX")),
                useUnmergedTree = true,
            ).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertTrue("Long chip label at 200% scale must ellipsize", layouts.single().isLineEllipsized(0))
        composeRule.onNodeWithText("Verify release checklist").assertExists()
        assertWordsWhole("Waiting for you")
        composeRule
            .onNodeWithTag(TAG)
            .captureRoboImage("src/test/snapshots/agent_overview_multi_narrow_rtl_large.png")
    }

    /** [text] wraps between its words only: the reserved Stop place leaves it enough width at any text size. */
    private fun assertWordsWhole(text: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText(text)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val brokenWords = (1 until layout.lineCount).count { text[layout.getLineStart(it) - 1] != ' ' }
        assertEquals("words of $text broken across lines", 0, brokenWords)
    }

    /** Changing the selected agent scrolls an offscreen chip into view in both directions. */
    @Test
    @Config(qualifiers = "w320dp-h1400dp-mdpi")
    fun switcherScrollsSelectedChipIntoViewWhenSelectionChanges() {
        val base = overview(AgentStatus.Working, rights = PROMPT_ONLY)
        val second = claudeOverviewFor(base)
        val third =
            second.copy(
                session = second.session.copy(rowId = "session-3", agentPubkeyHex = GEMINI_HEX),
                body = second.body.copy(label = "staging"),
            )
        val fourth =
            second.copy(
                session = second.session.copy(rowId = "session-4", agentPubkeyHex = FOURTH_HEX),
                body = second.body.copy(label = "production"),
            )
        val all = listOf(base, second, third, fourth)
        val names =
            mapOf(
                base.agentPubkeyHex to "Codex Build Orchestrator",
                second.agentPubkeyHex to "Claude Code Reviewer",
                third.agentPubkeyHex to "Gemini Release Verifier",
                fourth.agentPubkeyHex to "Workshop Deployment Monitor",
            )
        var selectedHex by mutableStateOf(base.agentPubkeyHex)
        setContent(dark = false, rtl = false, fontScale = DOUBLE_FONT, width = 320.dp) {
            AgentOverviewSwitcher(
                overviews = all,
                selectedHex = selectedHex,
                nameOf = { names.getValue(it) },
                pictureOf = { null },
                onSelect = { selectedHex = it },
            )
        }
        composeRule.waitForIdle()
        val switcherBounds = composeRule.onNodeWithTag(AGENT_OVERVIEW_SWITCHER_TAG).fetchSemanticsNode().boundsInRoot

        fun assertChipVisible(hex: String) {
            val chip = composeRule.onNodeWithTag("$AGENT_OVERVIEW_CHIP_TAG_PREFIX.$hex")
            chip.assertIsSelected()
            val bounds = chip.fetchSemanticsNode().boundsInRoot
            assertTrue(
                "Selected chip $hex must be inside switcher bounds ($bounds vs $switcherBounds)",
                bounds.left >= switcherBounds.left && bounds.right <= switcherBounds.right,
            )
        }

        assertChipVisible(base.agentPubkeyHex)
        selectedHex = FOURTH_HEX
        composeRule.waitForIdle()
        assertChipVisible(FOURTH_HEX)
        selectedHex = base.agentPubkeyHex
        composeRule.waitForIdle()
        assertChipVisible(base.agentPubkeyHex)
    }

    /**
     * Opening Agent details explicitly for agent B when A has a session and B has activity but no session must keep
     * B selected in an unavailable state and never offer A's controls or New session action.
     */
    @Test fun openingExplicitlyRequestedAgentWithoutSessionNeverShowsOtherAgentsControls() {
        val codex = overview(AgentStatus.Working, rights = PROMPT_ONLY)
        val claude = claudeOverviewFor(codex)
        var overviews by mutableStateOf(listOf(codex))
        var selectedHex by mutableStateOf<String?>(CLAUDE_HEX)
        var displayedHex by mutableStateOf<String?>(null)
        val requests = mutableListOf<AgentRequest>()
        setContent(dark = false) {
            val selection = resolveAgentOverviewSelection(overviews, selectedHex, displayedHex)
            val unavailableHex = (selection as? AgentOverviewSelection.Unavailable)?.agentPubkeyHex
            if (selection is AgentOverviewSelection.Overview) {
                val hex = selection.agentPubkeyHex
                if (!hex.equals(selectedHex, ignoreCase = true)) SideEffect { selectedHex = hex }
                if (!hex.equals(displayedHex, ignoreCase = true)) SideEffect { displayedHex = hex }
            } else if (displayedHex != null) {
                SideEffect { displayedHex = null }
            }
            val nameOf: (String) -> String = { if (it == CLAUDE_HEX) "Claude Code" else "Codex" }
            AgentOverviewLayout(onOpenActivity = {}) {
                if (overviews.size > 1 || (unavailableHex != null && overviews.isNotEmpty())) {
                    val hex = selection?.agentPubkeyHex
                    AgentOverviewSwitcher(overviews, hex, nameOf, { null }, { selectedHex = it }, unavailableHex)
                }
                when (selection) {
                    is AgentOverviewSelection.Overview -> {
                        val people =
                            AgentOverviewPeople(VIEWER_ID, nameOf(selection.agentPubkeyHex), null) {
                                if (it == ALICE) "Alice" else it
                            }
                        val actions = AgentItemActions("Agent", enabled = true, onSend = { requests += it })
                        AgentOverviewSection(selection.overview, people, actions)
                    }
                    is AgentOverviewSelection.Unavailable ->
                        AgentOverviewUnavailableSection(selection.agentPubkeyHex, "Claude Code", null)
                    null -> Unit
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals(CLAUDE_HEX, selectedHex)
        assertNull(displayedHex)
        composeRule.onNodeWithTag("$AGENT_OVERVIEW_CHIP_TAG_PREFIX.$CLAUDE_HEX").assertIsSelected()
        composeRule.onNodeWithText("No active session").assertExists()
        composeRule.onNodeWithText("Fix the greeting").assertDoesNotExist()
        composeRule.onNodeWithText("New session").assertDoesNotExist()
        composeRule.onNodeWithText("Activity").assertIsEnabled()

        overviews = listOf(codex, claude)
        composeRule.waitForIdle()
        assertEquals(CLAUDE_HEX, selectedHex)
        assertEquals(CLAUDE_HEX, displayedHex)
        composeRule.onNodeWithText("Review pull request").assertExists()
        composeRule.onNodeWithText("New session").assertIsEnabled()
        assertTrue(requests.isEmpty())
    }

    /**
     * Selected agent persists across reordering and new sessions, and falls back only after a displayed agent
     * disappears.
     */
    @Test fun selectedAgentPersistsAcrossNewAgentAndFallsBackWhenRemoved() {
        val codex = overview(AgentStatus.Working, rights = PROMPT_ONLY)
        val claude = claudeOverviewFor(codex)
        val third =
            claude.copy(
                session = claude.session.copy(rowId = "session-3", agentPubkeyHex = GEMINI_HEX),
                body = claude.body.copy(title = "Triage bugs", label = "server"),
            )
        var overviews by mutableStateOf(listOf(codex, claude))
        var selectedHex by mutableStateOf<String?>(null)
        var displayedHex by mutableStateOf<String?>(null)
        composeRule.setContent {
            val selection = resolveAgentOverviewSelection(overviews, selectedHex, displayedHex)
            if (selection is AgentOverviewSelection.Overview) {
                val displayed = selection.agentPubkeyHex
                if (!displayed.equals(selectedHex, ignoreCase = true)) {
                    SideEffect { selectedHex = displayed }
                }
                if (!displayed.equals(displayedHex, ignoreCase = true)) {
                    SideEffect { displayedHex = displayed }
                }
            }
        }
        composeRule.waitForIdle()
        // Initial display without preselection latches Codex, so reordering Claude first keeps Codex selected.
        assertEquals(codex.agentPubkeyHex, selectedHex)
        assertEquals(codex.agentPubkeyHex, displayedHex)
        overviews = listOf(claude, codex)
        composeRule.waitForIdle()
        assertEquals(
            AgentOverviewSelection.Overview(codex),
            resolveAgentOverviewSelection(overviews, selectedHex, displayedHex),
        )
        // Explicit switch to Claude survives a new agent; removing displayed Claude latches fallback (Codex).
        selectedHex = CLAUDE_HEX
        overviews = listOf(codex, claude, third)
        composeRule.waitForIdle()
        assertEquals(CLAUDE_HEX, displayedHex)
        assertEquals(
            AgentOverviewSelection.Overview(claude),
            resolveAgentOverviewSelection(overviews, selectedHex, displayedHex),
        )
        overviews = listOf(codex, third)
        composeRule.waitForIdle()
        assertEquals(codex.agentPubkeyHex, selectedHex)
        assertEquals(codex.agentPubkeyHex, displayedHex)
        overviews = listOf(third, codex)
        composeRule.waitForIdle()
        assertEquals(
            AgentOverviewSelection.Overview(codex),
            resolveAgentOverviewSelection(overviews, selectedHex, displayedHex),
        )
    }

    private fun geminiOverviewFor(base: AgentOverview): AgentOverview =
        claudeOverviewFor(base).let { claude ->
            claude.copy(
                session = base.session.copy(rowId = "session-gemini", agentPubkeyHex = GEMINI_HEX, harness = "gemini"),
                body = claude.body.copy(title = "Verify release checklist", label = "production-cluster"),
                status = AgentStatus.WaitingForYou,
            )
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
        rtl: Boolean = rtlLarge,
        fontScale: Float = if (rtlLarge) LARGE_FONT else 1f,
        width: Dp = 360.dp,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
            ShotsTheme(
                darkTheme = dark,
                amoled = rtlLarge,
                fontScale = fontScale,
                rtl = direction == LayoutDirection.Rtl,
            ) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(Modifier.width(width).padding(vertical = WhiteNoiseSpacing.Related).testTag(TAG)) {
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
            body.settings.map {
                if (it.id == "effort") it.copy(options = listOf("low", "medium", "high"), suggested = false) else it
            }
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
        const val DOUBLE_FONT = 2f
        val ALICE = "33".repeat(32)
        val CLAUDE_HEX = "cc".repeat(32)
        val GEMINI_HEX = "dd".repeat(32)
        val FOURTH_HEX = "ee".repeat(32)
        val PROMPT_ONLY =
            AgentSessionRights(
                prompt = AgentRightHolders.Members(listOf(ALICE, VIEWER_ID)),
                approve = AgentRightHolders.Members(listOf(ALICE)),
            )
    }
}
