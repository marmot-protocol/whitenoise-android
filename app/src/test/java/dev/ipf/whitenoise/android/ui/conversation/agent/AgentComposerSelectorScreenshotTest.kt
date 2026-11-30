package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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

    /** The menu lists each agent with its status, settings and, after the last, the details link. */
    @Test
    fun menuLight() = recordMenu(dark = false, LayoutDirection.Ltr, fontScale = 1f, "light")

    /** The same menu in the AMOLED theme. */
    @Test
    fun menuDark() = recordMenu(dark = true, LayoutDirection.Ltr, fontScale = 1f, "dark")

    /** The menu mirrors in right-to-left and keeps its values readable in a large font. */
    @Test
    fun menuRtlLarge() = recordMenu(dark = false, LayoutDirection.Rtl, fontScale = 1.3f, "rtl_large")

    /** One setting's options, the current one selected, under a row back to the agents. */
    @Test
    fun optionsLight() {
        setThemed(dark = false) {
            Box(Modifier.padding(16.dp).testTag(TAG)) {
                AgentSelectorOptionsContent(codex.settings.first().setting, onBack = {}, onChoose = {})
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
