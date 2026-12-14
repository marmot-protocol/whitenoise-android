package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.core.agent.addressedToAgent
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** The composer's agent button in each status and lab, its menu of agents and settings, and one setting's options. */
@Config(qualifiers = "w360dp-h800dp-xhdpi")
class AgentComposerSelectorScreenshotTest : ShotsComposeV2Test() {
    /** Idle agents of each lab, and the contact avatar for an unknown model, in the light theme. */
    @Test fun buttonIdleLight() = recordButtons(AgentStatus.Idle, dark = false, "idle_light")

    /** Idle agents in the AMOLED theme, where the OpenAI mark turns light. */
    @Test fun buttonIdleDark() = recordButtons(AgentStatus.Idle, dark = true, "idle_dark")

    /** A working agent is ringed by a thin progress indicator. */
    @Test fun buttonWorking() = recordButtons(AgentStatus.Working, dark = false, "working")

    /** An agent waiting for the viewer carries a badge. */
    @Test fun buttonWaitingForYou() = recordButtons(AgentStatus.WaitingForYou, dark = false, "waiting_for_you")

    /** Before the first read lands, the contact avatars hold the slot without a status. */
    @Test fun buttonLoading() {
        setThemed(dark = false) {
            Row(Modifier.padding(8.dp).testTag(TAG)) {
                listOf(codex, local).forEach {
                    AgentSelectorButton(agentButtonFace(listOf(it.loading())), expanded = false, onClick = {})
                }
            }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_selector_button_loading.png")
    }

    /** Opened before the first read lands, the menu names each agent with a loading line and keeps Agent details. */
    @Test fun menuLoading() {
        setThemed(dark = false) {
            Box(Modifier.padding(16.dp).testTag(TAG)) {
                AgentSelectorMenuContent(listOf(codex.loading(), claude.loading()), { _, _ -> }, onDetails = {})
            }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_selector_menu_loading.png")
    }

    /** The menu lists each agent with its status and settings, then the details link in a group of its own. */
    @Test fun menuLight() = recordMenu(dark = false, LayoutDirection.Ltr, fontScale = 1f, "light")

    /** The same menu in the AMOLED theme. */
    @Test fun menuDark() = recordMenu(dark = true, LayoutDirection.Ltr, fontScale = 1f, "dark")

    /** The menu mirrors in right-to-left and keeps its values readable in a large font. */
    @Test fun menuRtlLarge() = recordMenu(dark = false, LayoutDirection.Rtl, fontScale = 1.3f, "rtl_large")

    /** One setting's options, the current one selected, under a row back to the agents that names the agent. */
    @Test fun optionsLight() {
        setThemed(dark = false) {
            Box(Modifier.padding(16.dp).testTag(TAG)) {
                AgentSelectorOptionsContent(codex.name, codex.settings.first().setting, onBack = {}, onChoose = {})
            }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_selector_options_light.png")
    }

    /**
     * Multi-agent button without badges: the neutral Agents mark while nobody works and nothing is targeted, the
     * working agent's own mark, two working agents stacked, the targeted agent ringed, and the working agent shown
     * while another agent stays targeted.
     */
    @Test fun buttonMultiLight() {
        val idle = codex.copy(status = AgentStatus.Idle)
        val faces =
            listOf(
                listOf(idle, claude),
                listOf(codex, claude),
                listOf(codex, claude.copy(status = AgentStatus.Working)),
                listOf(idle, claude.copy(targeted = true)),
                listOf(codex, claude.copy(targeted = true)),
                listOf(codex.copy(targeted = true), claude.copy(status = AgentStatus.Working)),
            )
        setThemed(dark = false) {
            Row(Modifier.padding(8.dp).testTag(TAG)) {
                faces.forEach { entries ->
                    AgentSelectorButton(agentButtonFace(entries), expanded = false, onClick = {}, agentCount = 2)
                }
            }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_selector_button_multi_light.png")
    }

    /**
     * TalkBack names the working agent, any other worker, and the agent the viewer's messages mention. When the shown
     * agent stops, its face stays for a moment before the target takes over.
     */
    @Test fun multiAgentTalkBackNamesTheWorkerAndTarget() {
        var entries by mutableStateOf(listOf(codex, claude.copy(targeted = true)))
        setThemed(dark = false) {
            Box(Modifier.padding(top = 600.dp, start = 16.dp)) {
                AgentComposerSelector(entries, onSet = { _, _, _ -> }, onDetails = {})
            }
        }
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionEquals("Codex, working. Agent options. Your messages mention Claude Code")
        composeRule.onNodeWithTag(AGENT_SELECTOR_SELECTED_TAG, useUnmergedTree = true).assertDoesNotExist()

        entries = listOf(codex, claude.copy(status = AgentStatus.Working))
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionEquals("Codex, working. Agent options. Also working: Claude Code")
        composeRule.onNodeWithTag(AGENT_SELECTOR_ALSO_WORKING_TAG, useUnmergedTree = true).assertExists()

        composeRule.mainClock.autoAdvance = false
        entries = listOf(codex.copy(status = AgentStatus.Idle), claude.copy(targeted = true))
        composeRule.mainClock.advanceTimeByFrame()
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionEquals("Codex, ready. Agent options. Your messages mention Claude Code")

        composeRule.mainClock.advanceTimeBy(AFTER_FACE_HOLD_MILLIS)
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionEquals("Claude Code, ready. Agent options. Your messages mention Claude Code")
        composeRule.onNodeWithTag(AGENT_SELECTOR_SELECTED_TAG, useUnmergedTree = true).assertExists()
    }

    /** A pause behind the front agent's hold keeps an agent's face shown rather than flashing the shared mark. */
    @Test fun staggeredPausesKeepAnAgentShown() {
        var entries by mutableStateOf(listOf(codex, claude.copy(status = AgentStatus.Working)))
        setThemed(dark = false) {
            Box(Modifier.padding(top = 600.dp, start = 16.dp)) {
                AgentComposerSelector(entries, onSet = { _, _, _ -> }, onDetails = {})
            }
        }
        val idleCodex = codex.copy(status = AgentStatus.Idle)
        composeRule.mainClock.autoAdvance = false
        entries = listOf(idleCodex, claude.copy(status = AgentStatus.Working))
        composeRule.mainClock.advanceTimeBy(STAGGERED_PAUSE_MILLIS)
        entries = listOf(idleCodex, claude)
        composeRule.mainClock.advanceTimeBy(STAGGERED_PAUSE_MILLIS)
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionEquals("Claude Code, ready. Agent options")

        composeRule.mainClock.advanceTimeBy(AFTER_FACE_HOLD_MILLIS)
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionEquals("2 agents in this chat. Agent options")
    }

    /** Single-agent popup: shows only actionable quick controls (Model, Reasoning effort and Mode) + Agent details. */
    @Test fun singleMenuLight() {
        setThemed(dark = false) {
            Box(Modifier.padding(16.dp).testTag(TAG)) {
                AgentSelectorMenuContent(
                    entries = listOf(codexWithExtraSettings),
                    onSetting = { _, _ -> },
                    onDetails = {},
                    onTarget = {},
                )
            }
        }
        composeRule.onNodeWithText("Model").assertExists()
        composeRule.onNodeWithText("Reasoning effort").assertExists()
        composeRule.onNodeWithText("Mode").assertExists()
        composeRule.onNodeWithText("Sandbox").assertDoesNotExist()
        composeRule.onNodeWithText("Folder").assertDoesNotExist()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_selector_single_menu_light.png")
    }

    /** Multi-agent drill-in page: Back header, Mention toggle, quick settings, and Agent details. */
    @Test fun agentDrillInLight() {
        setThemed(dark = false) {
            Box(Modifier.padding(16.dp).testTag(TAG)) {
                AgentSelectorAgentPageContent(
                    entry = claude.copy(targeted = true),
                    onBack = {},
                    onSetting = {},
                    onDetails = {},
                    onTarget = {},
                )
            }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_selector_agent_page_light.png")
    }

    /**
     * Multi-agent chats open on a compact one-row-per-agent list; tapping an agent drills into its quick settings,
     * choosing an option sends through the selector and closes the menu, and disabled settings stay out of the popup.
     */
    @Test fun menuChangesASettingAndOpensDetails() {
        val sets = mutableListOf<Triple<String, String, String>>()
        val detailAgents = mutableListOf<String?>()
        setThemed(dark = false) {
            Box(Modifier.padding(top = 600.dp, start = 16.dp)) {
                AgentComposerSelector(
                    entries = listOf(codex.copy(status = AgentStatus.Idle), claude),
                    onSet = { entry, setting, value -> sets += Triple(entry.name, setting.id, value) },
                    onDetails = {},
                    onAgentDetails = { detailAgents += it },
                )
            }
        }
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionEquals("2 agents in this chat. Agent options")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.DropdownList))
            .performClick()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertExists()
        // Multi-agent root stays compact: individual settings do not bloat the root list.
        composeRule.onNodeWithText("Sandbox").assertDoesNotExist()
        // Drill into Codex to change its model.
        composeRule.onNodeWithText("Codex").performClick()
        composeRule.onAllNodesWithText("Model")[0].performClick()
        composeRule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG).assertExists()
        composeRule.onNodeWithText("gpt-5.1-codex").performClick()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG).assertDoesNotExist()
        assertEquals(listOf(Triple("Codex", "model", "gpt-5.1-codex")), sets)

        // Choosing the current value closes the menu without a request.
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        composeRule.onNodeWithText("Codex").performClick()
        composeRule.onAllNodesWithText("Model")[0].performClick()
        composeRule.onNodeWithText("gpt-5.1").performClick()
        composeRule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG).assertDoesNotExist()
        assertEquals(1, sets.size)

        // Agent details from Claude's drill-in passes Claude's pubkey so overview pre-selects Claude.
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        composeRule.onNodeWithText("Claude Code").performClick()
        composeRule.onNodeWithText("Sandbox").assertDoesNotExist()
        composeRule.onNodeWithText("Agent details").performClick()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertDoesNotExist()
        assertEquals(listOf(claude.pubkeyHex), detailAgents)
        assertEquals(1, sets.size)
    }

    /** Same-name, same-model agents keep their installation labels visible in both the list and drill-in header. */
    @Test fun multiAgentListAndBackHeaderShowInstallationLabels() {
        val laptop = codex.copy(pubkeyHex = "b1".repeat(32), status = AgentStatus.Idle, label = "laptop")
        val server = codex.copy(pubkeyHex = "b2".repeat(32), status = AgentStatus.Idle, label = "server")
        setThemed(dark = false) {
            Box(Modifier.padding(top = 600.dp, start = 16.dp)) {
                AgentComposerSelector(listOf(laptop, server), onSet = { _, _, _ -> }, onDetails = {})
            }
        }
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        composeRule.onNodeWithText("laptop · Ready · gpt-5.1").assertExists()
        composeRule.onNodeWithText("server · Ready · gpt-5.1").assertExists()
        composeRule.onNodeWithText("laptop · Ready · gpt-5.1").performClick()
        composeRule.onNodeWithText("laptop · Ready").assertExists()
        composeRule.onNodeWithText("server · Ready · gpt-5.1").assertDoesNotExist()
    }

    /** A placeholder names the agent without a status for TalkBack, and its menu says the session is loading. */
    @Test fun loadingAgentOpensItsMenu() {
        var details = 0
        setThemed(dark = false) {
            Box(Modifier.padding(top = 600.dp, start = 16.dp)) {
                AgentComposerSelector(listOf(codex.loading()), onSet = { _, _, _ -> }, onDetails = { details++ })
            }
        }
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionEquals("Codex. Agent options")
            .performClick()
        composeRule.onNodeWithText("Loading…").assertExists()
        composeRule.onNodeWithText("Agent details").performClick()
        composeRule.waitForIdle()
        assertEquals(1, details)
    }

    /**
     * The button opens nothing while disabled, as during a recording, or while the toolbar refuses activation, and an
     * open menu closes when the button becomes disabled.
     */
    @Test fun disabledOrInactiveButtonKeepsTheMenuClosed() {
        var enabled by mutableStateOf(false)
        var canActivate = true
        setThemed(dark = false) {
            Box(Modifier.padding(top = 600.dp, start = 16.dp)) {
                AgentComposerSelector(
                    entries = listOf(codex),
                    onSet = { _, _, _ -> },
                    onDetails = {},
                    enabled = enabled,
                    canActivate = { canActivate },
                )
            }
        }
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).assertIsNotEnabled()
        enabled = true
        canActivate = false
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertDoesNotExist()
        canActivate = true
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertExists()
        enabled = false
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertDoesNotExist()
    }

    /** Live status changes reorder the button, but the open menu keeps its groups where they were until it closes. */
    @Test fun openMenuKeepsItsOrder() {
        var entries by mutableStateOf(listOf(codex, claude))
        setThemed(dark = false) {
            Box(Modifier.padding(top = 600.dp, start = 16.dp)) {
                AgentComposerSelector(entries, onSet = { _, _, _ -> }, onDetails = {})
            }
        }
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        assertEquals(listOf("Codex", "Claude Code"), menuOrder())
        entries = listOf(claude.copy(status = AgentStatus.WaitingForYou), codex)
        composeRule.waitForIdle()
        assertEquals(listOf("Codex", "Claude Code"), menuOrder())
        // The button names the working agent and still announces another agent waiting for the viewer.
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionEquals("Codex, working. Agent options. Claude Code waiting for you")
        // Closing and reopening the menu takes the new order.
        composeRule.onNodeWithText("Agent details").performClick()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        assertEquals(listOf("Claude Code", "Codex"), menuOrder())
    }

    /** Untargeted multi-agent TalkBack labels keep waiting-agent status and prioritize WaitingForYou over Waiting. */
    @Test fun multiAgentUntargetedTalkBackAnnouncesWaitingAgent() {
        val codex = codex.copy(status = AgentStatus.Idle)
        var entries by mutableStateOf(listOf(codex, local))
        setThemed(dark = false) {
            Box(Modifier.padding(top = 600.dp, start = 16.dp)) {
                AgentComposerSelector(entries, onSet = { _, _, _ -> }, onDetails = {})
            }
        }
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionEquals("2 agents in this chat, Workshop waiting for an answer. Agent options")

        entries = listOf(codex, local, gemini)
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionEquals("3 agents in this chat, Gemini CLI waiting for you. Agent options")

        entries = listOf(codex, claude)
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionEquals("2 agents in this chat. Agent options")
    }

    /**
     * An open options page follows the live session: it closes back to the agents when the session changes or the
     * setting may no longer change, so a stale page never sends.
     */
    @Test fun staleOptionsPageClosesWithoutSending() {
        val sets = mutableListOf<String>()
        var entries by mutableStateOf(listOf(codex))
        setThemed(dark = false) {
            Box(Modifier.padding(top = 600.dp, start = 16.dp)) {
                AgentComposerSelector(entries, onSet = { _, _, value -> sets += value }, onDetails = {})
            }
        }
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        composeRule.onNodeWithText("Model").performClick()
        composeRule.onNodeWithText("Codex · Model").assertExists()
        entries = listOf(codex.copy(session = "session-2"))
        composeRule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertExists()
        composeRule.onNodeWithText("Model").performClick()
        entries = listOf(entries.single().copy(settings = entries.single().settings.map { it.copy(enabled = false) }))
        composeRule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG).assertDoesNotExist()
        assertEquals(emptyList<String>(), sets)
    }

    /** Late choices replace suggestions in place. Only explicit targeting changes the next mention. */
    @Test fun changingSecondAgentModelPreservesTargetUntilHandoff() {
        val changes = mutableListOf<Triple<String, String, String>>()
        val target = AgentMessageTarget()
        target.toggle(codex.pubkeyHex, "npub1first")
        var second by mutableStateOf(claude.copy(settings = listOf(setting("model", "Model", "a"))))
        setThemed(dark = false) {
            Box(Modifier.padding(top = 600.dp, start = 16.dp)) {
                AgentComposerSelector(
                    entries = listOf(codex, second).map { it.copy(targeted = target.targets(it.pubkeyHex)) },
                    onSet = { entry, setting, value -> changes += Triple(entry.pubkeyHex, setting.id, value) },
                    onDetails = {},
                    onTarget = { target.toggle(it.pubkeyHex, "npub1second") },
                )
            }
        }

        fun openSecond() {
            composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
            composeRule.onNodeWithText("Claude Code").performClick()
        }

        openSecond()
        composeRule.onNodeWithText("Model").performClick()
        composeRule.onNode(hasSetTextAction()).assertDoesNotExist()
        composeRule
            .onNodeWithText("This agent hasn't shared any choices yet.")
            .assertHasNoClickAction()
            .assertIsEnabled()
        val suggested = AgentSessionSetting("model", "Model", "a", listOf("a", "preview"), suggested = true)
        second = second.copy(settings = listOf(AgentSelectorSetting(suggested, true)))
        val notice = composeRule.onNodeWithText("Suggestions only. Availability depends on the agent.")
        notice.assertHasNoClickAction().assertIsEnabled()
        composeRule.onNodeWithText("preview").assertExists()
        second = second.copy(settings = listOf(setting("model", "Model", "a", listOf("a", "b", "c"))))
        notice.assertDoesNotExist()
        composeRule.onNodeWithText("preview").assertDoesNotExist()
        composeRule.onNodeWithText("gpt-5.1").assertDoesNotExist()
        composeRule.onNodeWithText("c").performClick()
        assertEquals(listOf(Triple(claude.pubkeyHex, "model", "c")), changes)
        assertEquals("@npub1first Continue", addressedToAgent("Continue", target.agent?.npub))
        openSecond()
        composeRule.onNodeWithTag(AGENT_SELECTOR_TARGET_ROW_TAG).performClick()
        assertEquals("@npub1second Continue", addressedToAgent("Continue", target.agent?.npub))
    }

    private fun menuOrder(): List<String> =
        listOf("Codex", "Claude Code")
            .map { name -> name to top(name) }
            .sortedBy { it.second }
            .map { it.first }

    private fun top(text: String): Float =
        composeRule
            .onNodeWithText(text)
            .fetchSemanticsNode()
            .boundsInRoot.top

    private fun recordButtons(
        status: AgentStatus,
        dark: Boolean,
        suffix: String,
    ) {
        setThemed(dark) {
            Row(Modifier.padding(8.dp).testTag(TAG)) {
                listOf(codex, claude, gemini, antigravity, local).forEach { entry ->
                    val face = agentButtonFace(listOf(entry.copy(status = status)))
                    AgentSelectorButton(face, expanded = false, onClick = {})
                }
            }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_selector_button_$suffix.png")
    }

    private fun recordMenu(
        dark: Boolean,
        direction: LayoutDirection,
        fontScale: Float,
        suffix: String,
    ) {
        setThemed(dark, direction, fontScale) {
            Box(Modifier.padding(16.dp).testTag(TAG)) {
                AgentSelectorMenuContent(listOf(codex, claude, gemini, local), onSetting = { _, _ -> }, onDetails = {})
            }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_selector_menu_$suffix.png")
    }

    private fun setThemed(
        dark: Boolean,
        direction: LayoutDirection = LayoutDirection.Ltr,
        fontScale: Float = 1f,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = dark, fontScale = fontScale, rtl = direction == LayoutDirection.Rtl) {
                Surface(content = content)
            }
        }
    }

    private companion object {
        const val TAG = "agent-selector"

        /** Past the 1.5 s the button keeps a stopped agent's face. */
        const val AFTER_FACE_HOLD_MILLIS = 2_000L

        /** Two steps that together pass the front's 1.5 s hold while the agent behind is still held. */
        const val STAGGERED_PAUSE_MILLIS = 1_000L

        /** The entry as the composer shows it before the first read of the agent's session lands. */
        fun AgentSelectorEntry.loading() = AgentSelectorEntry(pubkeyHex, name, null, null, null, emptyList(), true)

        fun setting(
            id: String,
            label: String,
            value: String,
            options: List<String> = emptyList(),
            enabled: Boolean = true,
        ) = AgentSelectorSetting(AgentSessionSetting(id, label, value, options), enabled)

        val codex =
            AgentSelectorEntry(
                pubkeyHex = "a1".repeat(32),
                name = "Codex",
                pictureUrl = null,
                status = AgentStatus.Working,
                session = "session-1",
                lab = AgentLab.OpenAi,
                settings =
                    listOf(
                        setting("model", "Model", "gpt-5.1", listOf("gpt-5.1", "gpt-5.1-codex", "o3")),
                        setting("effort", "Reasoning effort", "medium", listOf("low", "medium", "high")),
                    ),
            )
        val codexWithExtraSettings =
            codex.copy(
                settings =
                    codex.settings +
                        listOf(
                            setting("mode", "Mode", "default", listOf("default", "plan")),
                            setting("sandbox", "Sandbox", "workspace-write", listOf("read-only"), enabled = false),
                            setting("cwd", "Folder", "/srv/codex"),
                        ),
            )
        val claude =
            AgentSelectorEntry(
                pubkeyHex = "b2".repeat(32),
                name = "Claude Code",
                pictureUrl = null,
                status = AgentStatus.Idle,
                session = "session-1",
                lab = AgentLab.Anthropic,
                settings =
                    listOf(
                        setting("model", "Model", "claude-sonnet-4-5", listOf("claude-sonnet-4-5", "claude-opus-4-1")),
                        setting("sandbox", "Sandbox", "workspace-write", listOf("read-only"), enabled = false),
                    ),
            )
        val gemini =
            AgentSelectorEntry(
                pubkeyHex = "c3".repeat(32),
                name = "Gemini CLI",
                pictureUrl = null,
                status = AgentStatus.WaitingForYou,
                lab = AgentLab.Google,
                settings =
                    listOf(setting("model", "Model", "gemini-2.5-pro", listOf("gemini-2.5-pro", "gemini-2.5-flash"))),
            )
        val antigravity =
            AgentSelectorEntry(
                pubkeyHex = "e5".repeat(32),
                name = "Antigravity",
                pictureUrl = null,
                status = AgentStatus.Idle,
                lab = AgentLab.Antigravity,
                settings = listOf(setting("model", "Model", "claude-sonnet-4-5")),
            )
        val local =
            AgentSelectorEntry(
                pubkeyHex = "d4".repeat(32),
                name = "Workshop",
                pictureUrl = null,
                status = AgentStatus.Waiting,
                lab = null,
                settings =
                    listOf(
                        setting("model", "Model", "llama-3.3-70b"),
                        setting("cwd", "Folder", "/srv/workshop"),
                    ),
            )
    }
}
