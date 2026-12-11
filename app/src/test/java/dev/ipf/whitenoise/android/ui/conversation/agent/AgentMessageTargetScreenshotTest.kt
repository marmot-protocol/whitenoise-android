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
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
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

/** Choosing the agent the viewer's group messages go to: the menu row, the button's @ badge and what TalkBack reads. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-xhdpi")
class AgentMessageTargetScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Each agent offers the row first; the targeted one shows a check in place of the @. */
    @Test
    fun menuLight() = recordMenu(dark = false, LayoutDirection.Ltr, fontScale = 1f, "light")

    /** The same menu in the AMOLED theme. */
    @Test
    fun menuDark() = recordMenu(dark = true, LayoutDirection.Ltr, fontScale = 1f, "dark")

    /** The row mirrors in right-to-left and keeps its label on one line in a large font. */
    @Test
    fun menuRtlLarge() = recordMenu(dark = false, LayoutDirection.Rtl, fontScale = 1.3f, "rtl_large")

    /** The @ badge sits on the bottom corner, clear of the waiting badge and the working ring. */
    @Test
    fun buttonsLight() = recordButtons(dark = false, "light")

    /** The badge in the AMOLED theme. */
    @Test
    fun buttonsDark() = recordButtons(dark = true, "dark")

    /**
     * Choosing the row sends the agent through the selector and closes the menu; the button then shows that agent
     * ahead of a more urgent one and TalkBack says the viewer's messages mention it.
     */
    @Test
    fun choosingAnAgentMovesTheButtonToIt() {
        val chosen = mutableListOf<String>()
        var targeted by mutableStateOf<String?>(null)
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
        composeRule.onNodeWithTag("$AGENT_SELECTOR_AGENT_ROW_TAG_PREFIX.${claude.pubkeyHex}").performClick()
        composeRule.onNodeWithTag(AGENT_SELECTOR_TARGET_ROW_TAG).assertIsOff()
        composeRule.onNodeWithTag(AGENT_SELECTOR_TARGET_ROW_TAG).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertDoesNotExist()
        assertEquals(listOf("Claude Code"), chosen)
        composeRule
            .onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
            .assertContentDescriptionEquals("Claude Code, ready. Agent options. Your messages mention Claude Code")
        composeRule.onNodeWithTag(AGENT_SELECTOR_TARGET_BADGE_TAG, useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        composeRule.onNodeWithTag("$AGENT_SELECTOR_AGENT_ROW_TAG_PREFIX.${claude.pubkeyHex}").performClick()
        composeRule.onNodeWithTag(AGENT_SELECTOR_TARGET_ROW_TAG).assertIsSelected().assertIsOn()
    }

    /** Without a target action, as in a direct chat, the menu has no target row. */
    @Test
    fun noTargetActionHidesTheRow() {
        setThemed(dark = false) {
            AgentSelectorMenuContent(listOf(claude), onSetting = { _, _ -> }, onDetails = {})
        }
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
                )
            }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_target_menu_$suffix.png")
    }

    /** Records the targeted button in each status, so the @ badge is checked against every status color. */
    private fun recordButtons(
        dark: Boolean,
        suffix: String,
    ) {
        setThemed(dark) {
            Row(Modifier.padding(8.dp).testTag(TAG)) {
                listOf(AgentStatus.Idle, AgentStatus.Working, AgentStatus.WaitingForYou).forEach { status ->
                    AgentSelectorButton(claude.copy(status = status, targeted = true), expanded = false, onClick = {})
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
