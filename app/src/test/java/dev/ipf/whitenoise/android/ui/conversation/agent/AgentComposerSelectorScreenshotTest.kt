package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The composer's agent button in each status and lab, its menu of agents and settings, and one setting's options. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-xhdpi")
class AgentComposerSelectorScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Idle agents of each lab, and the contact avatar for an unknown model, in the light theme. */
    @Test
    fun buttonIdleLight() = recordButtons(AgentStatus.Idle, dark = false, "idle_light")

    /** Idle agents in the AMOLED theme, where the OpenAI mark turns light. */
    @Test
    fun buttonIdleDark() = recordButtons(AgentStatus.Idle, dark = true, "idle_dark")

    /** A working agent is ringed by a thin progress indicator. */
    @Test
    fun buttonWorking() = recordButtons(AgentStatus.Working, dark = false, "working")

    /** An agent waiting for the viewer carries a badge. */
    @Test
    fun buttonWaitingForYou() = recordButtons(AgentStatus.WaitingForYou, dark = false, "waiting_for_you")

    /** Before the first read lands, the contact avatars hold the slot without a status. */
    @Test
    fun buttonLoading() {
        setThemed(dark = false) {
            Row(Modifier.padding(8.dp).testTag(TAG)) {
                listOf(codex, local).forEach { AgentSelectorButton(it.loading(), expanded = false, onClick = {}) }
            }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_selector_button_loading.png")
    }

    /** Opened before the first read lands, the menu names each agent with a loading line and keeps Agent details. */
    @Test
    fun menuLoading() {
        setThemed(dark = false) {
            Box(Modifier.padding(16.dp).testTag(TAG)) {
                AgentSelectorMenuContent(listOf(codex.loading(), claude.loading()), { _, _ -> }, onDetails = {})
            }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_selector_menu_loading.png")
    }

    /** The menu lists each agent with its status and settings, then the details link in a group of its own. */
    @Test
    fun menuLight() = recordMenu(dark = false, LayoutDirection.Ltr, fontScale = 1f, "light")

    /** The same menu in the AMOLED theme. */
    @Test
    fun menuDark() = recordMenu(dark = true, LayoutDirection.Ltr, fontScale = 1f, "dark")

    /** The menu mirrors in right-to-left and keeps its values readable in a large font. */
    @Test
    fun menuRtlLarge() = recordMenu(dark = false, LayoutDirection.Rtl, fontScale = 1.3f, "rtl_large")

    /** One setting's options, the current one selected, under a row back to the agents that names the agent. */
    @Test
    fun optionsLight() {
        setThemed(dark = false) {
            Box(Modifier.padding(16.dp).testTag(TAG)) {
                AgentSelectorOptionsContent(codex.name, codex.settings.first().setting, onBack = {}, onChoose = {})
            }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_selector_options_light.png")
    }

    /**
     * The button names the agent and its status for TalkBack; a setting row opens its options in place, and an option
     * sends through the selector and closes the menu, as Agent details does.
     */
    @Test
    fun menuChangesASettingAndOpensDetails() {
        val sets = mutableListOf<Triple<String, String, String>>()
        var details = 0
        setThemed(dark = false) {
            Box(Modifier.padding(top = 600.dp, start = 16.dp)) {
                AgentComposerSelector(
                    entries = listOf(codex, claude),
                    onSet = { entry, setting, value -> sets += Triple(entry.name, setting.id, value) },
                    onDetails = { details++ },
                )
            }
        }
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionEquals("Codex, working. Agent options")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.DropdownList))
            .performClick()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertExists()
        // Claude's sandbox needs a right the viewer lacks, so its row cannot open.
        composeRule.onNodeWithText("Sandbox").assertIsNotEnabled()
        // Both agents have a model row; Codex's comes first.
        composeRule.onAllNodesWithText("Model")[0].performClick()
        composeRule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG).assertExists()
        composeRule.onNodeWithText("gpt-5.1-codex").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG).assertDoesNotExist()
        assertEquals(listOf(Triple("Codex", "model", "gpt-5.1-codex")), sets)

        // Choosing the current value closes the menu without a request.
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        composeRule.onAllNodesWithText("Model")[0].performClick()
        composeRule.onNodeWithText("gpt-5.1").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG).assertDoesNotExist()
        assertEquals(1, sets.size)

        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        composeRule.onNodeWithText("Agent details").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertDoesNotExist()
        assertEquals(1, details)
        assertEquals(1, sets.size)
    }

    /** A placeholder names the agent without a status for TalkBack, and its menu says the session is loading. */
    @Test
    fun loadingAgentOpensItsMenu() {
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
    @Test
    fun disabledOrInactiveButtonKeepsTheMenuClosed() {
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
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertDoesNotExist()
    }

    /** Live status changes reorder the button, but the open menu keeps its groups where they were until it closes. */
    @Test
    fun openMenuKeepsItsOrder() {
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
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionEquals("Claude Code, waiting for you. Agent options")
        // Closing and reopening the menu takes the new order.
        composeRule.onNodeWithText("Agent details").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        assertEquals(listOf("Claude Code", "Codex"), menuOrder())
    }

    /**
     * An open options page follows the live session: it closes back to the agents when the session changes or the
     * setting may no longer change, so a stale page never sends.
     */
    @Test
    fun staleOptionsPageClosesWithoutSending() {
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
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertExists()

        composeRule.onNodeWithText("Model").performClick()
        entries = listOf(entries.single().copy(settings = entries.single().settings.map { it.copy(enabled = false) }))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG).assertDoesNotExist()
        assertEquals(emptyList<String>(), sets)
    }

    /** The agents' names in the open menu from top to bottom. */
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
                listOf(codex, claude, gemini, local).forEach { entry ->
                    AgentSelectorButton(entry.copy(status = status), expanded = false, onClick = {})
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
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                WhiteNoiseTheme(darkTheme = dark, amoled = dark, fontScale = fontScale) {
                    Surface(content = content)
                }
            }
        }
    }

    private companion object {
        const val TAG = "agent-selector"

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
