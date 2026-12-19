package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.setFeatureShotSurface
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** Choosing the agent the viewer's group messages go to: the menu rows, the button and TalkBack. */
@Config(qualifiers = "w360dp-h800dp-xhdpi")
class AgentMessageTargetScreenshotTest : ShotsComposeV2Test() {
    /** The targeted agent's row is highlighted and says the viewer's messages mention it. */
    @Test fun menuLight() = recordMenu(dark = false, LayoutDirection.Ltr, fontScale = 1f, "light")

    /** The same menu in the AMOLED theme. */
    @Test fun menuDark() = recordMenu(dark = true, LayoutDirection.Ltr, fontScale = 1f, "dark")

    /** The row mirrors in right-to-left and keeps its label on one line in a large font. */
    @Test fun menuRtlLarge() = recordMenu(dark = false, LayoutDirection.Rtl, fontScale = 1.3f, "rtl_large")

    /** The targeted agent keeps its normal mark in each status. */
    @Test fun buttonsLight() = recordButtons(dark = false, "light")

    /** Targeted marks in the AMOLED theme. */
    @Test fun buttonsDark() = recordButtons(dark = true, "dark")

    /**
     * The @ control changes the highlighted target in place. The row opens settings and keeps that target.
     */
    @Test fun choosingAnAgentMovesTheButtonToIt() {
        val chosen = mutableListOf<String>()
        var targeted by mutableStateOf<String?>(gemini.pubkeyHex)
        setThemed(dark = false) {
            Box(Modifier.padding(top = 600.dp, start = 16.dp)) {
                AgentComposerSelector(
                    entries = listOf(gemini, claude).map { it.copy(targeted = it.pubkeyHex == targeted) },
                    onSet = { _, _, _ -> },
                    onDetails = {},
                    onTarget = { entry ->
                        chosen += entry.name
                        targeted = entry.pubkeyHex
                    },
                )
            }
        }
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        composeRule.onNodeWithTag(AGENT_SELECTOR_TARGET_ROW_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(agentMention(gemini)).assertIsOn()
        composeRule.onNodeWithTag(agentMention(claude)).assertIsOff().performTouchInput { click() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertExists()
        assertEquals(listOf("Claude Code"), chosen)
        composeRule
            .onNodeWithTag(agentMention(claude))
            .assertIsOn()
            .assertContentDescriptionEquals("Mention Claude Code in my messages")
        composeRule.onNodeWithTag(agentMention(gemini)).assertIsOff()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENTION_BADGE_TAG, useUnmergedTree = true).assertExists()
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionEquals(
                "Claude Code, ready. Agent options. Gemini CLI waiting for you. Your messages mention Claude Code",
            )
        composeRule
            .onNodeWithTag("$AGENT_SELECTOR_AGENT_OPEN_TAG_PREFIX.${claude.pubkeyHex}")
            .performTouchInput { click() }
        composeRule.onNodeWithTag(AGENT_SELECTOR_TARGET_ROW_TAG).assertDoesNotExist()
        assertEquals(listOf("Claude Code"), chosen)
    }

    /** Tapping the highlighted @ control clears the target. */
    @Test fun tappingTheSelectedMentionClearsTheTarget() {
        val chosen = mutableListOf<String>()
        var targeted by mutableStateOf<String?>(claude.pubkeyHex)
        setThemed(dark = false) {
            Box(Modifier.padding(top = 600.dp, start = 16.dp)) {
                AgentComposerSelector(
                    entries = listOf(gemini, claude).map { it.copy(targeted = it.pubkeyHex == targeted) },
                    onSet = { _, _, _ -> },
                    onDetails = {},
                    onTarget = { entry ->
                        chosen += entry.name
                        targeted = entry.pubkeyHex.takeUnless { it == targeted }
                    },
                )
            }
        }
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionEquals(
                "Claude Code, ready. Agent options. Gemini CLI waiting for you. Your messages mention Claude Code",
            )
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        composeRule.onNodeWithTag(AGENT_SELECTOR_TARGET_ROW_TAG).assertDoesNotExist()
        val row = composeRule.onNodeWithTag(agentMention(claude)).assertIsOn()
        row.performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertExists()
        row.assertIsOff()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENTION_BADGE_TAG, useUnmergedTree = true).assertDoesNotExist()
        assertEquals(listOf("Claude Code"), chosen)
        assertEquals(null, targeted)
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionEquals("2 agents in this chat, Gemini CLI waiting for you. Agent options")
    }

    /** Without a target action, as in a direct chat, the menu has no target row. */
    @Test fun noTargetActionHidesTheRow() {
        setThemed(dark = false) { AgentSelectorMenuContent(listOf(claude), onSetting = { _, _ -> }, onDetails = {}) }
        composeRule.onNodeWithTag(AGENT_SELECTOR_TARGET_ROW_TAG).assertDoesNotExist()
    }

    /** Records the menu with Claude Code targeted and Gemini not. */
    private fun recordMenu(
        dark: Boolean,
        direction: LayoutDirection,
        fontScale: Float,
        suffix: String,
    ) {
        setThemed(dark, direction, fontScale) {
            Box(Modifier.padding(16.dp).testTag(TAG)) {
                AgentSelectorMenuContent(
                    listOf(claude.copy(targeted = true), gemini),
                    onSetting = { _, _ -> },
                    onDetails = {},
                    onTarget = {},
                    onPickTarget = {},
                )
            }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_target_menu_$suffix.png")
    }

    /** Records the targeted button in each status, including the working and waiting states. */
    private fun recordButtons(
        dark: Boolean,
        suffix: String,
    ) {
        setThemed(dark) {
            Row(Modifier.padding(8.dp).testTag(TAG)) {
                listOf(AgentStatus.Idle, AgentStatus.Working, AgentStatus.WaitingForYou).forEach { status ->
                    val face = agentButtonFace(listOf(claude.copy(status = status, targeted = true)))
                    AgentSelectorButton(face, expanded = false, onClick = {})
                }
            }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_target_button_$suffix.png")
    }

    /** Sets [content] on a themed surface; dark also turns AMOLED on. */
    private fun setThemed(
        dark: Boolean,
        direction: LayoutDirection = LayoutDirection.Ltr,
        fontScale: Float = 1f,
        content: @Composable () -> Unit,
    ) = composeRule.setFeatureShotSurface(
        darkTheme = dark,
        amoled = dark,
        fontScale = fontScale,
        rtl = direction == LayoutDirection.Rtl,
        content = content,
    )

    /** Returns the tag for the agent’s root-page mention toggle. */
    private fun agentMention(entry: AgentSelectorEntry) = "$AGENT_SELECTOR_AGENT_MENTION_TAG_PREFIX.${entry.pubkeyHex}"

    private companion object {
        const val TAG = "agent-target"

        /** An enabled agent setting with [options]. */
        fun setting(
            id: String,
            label: String,
            value: String,
            options: List<String>,
        ) = AgentSelectorSetting(AgentSessionSetting(id, label, value, options), enabled = true)

        val claude =
            AgentSelectorEntry(
                pubkeyHex = "b2".repeat(32),
                name = "Claude Code",
                pictureUrl = null,
                status = AgentStatus.Idle,
                session = "session-1",
                lab = AgentLab.Anthropic,
                settings = listOf(setting("model", "Model", "claude-sonnet-4-5", listOf("claude-sonnet-4-5"))),
            )
        val gemini =
            AgentSelectorEntry(
                pubkeyHex = "c3".repeat(32),
                name = "Gemini CLI",
                pictureUrl = null,
                status = AgentStatus.WaitingForYou,
                session = "session-2",
                lab = AgentLab.Google,
                settings = listOf(setting("model", "Model", "gemini-2.5-pro", listOf("gemini-2.5-pro"))),
            )
    }
}
