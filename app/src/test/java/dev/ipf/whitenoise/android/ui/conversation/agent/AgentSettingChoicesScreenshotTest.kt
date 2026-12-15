package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.core.agent.parseAgentSetting
import dev.ipf.whitenoise.android.ui.conversation.LocalConversationMotionEnabled
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** Render the same session choices used by the composer, Agent details and Activity. */
@Config(qualifiers = "w360dp-h800dp-xhdpi")
class AgentSettingChoicesScreenshotTest : ShotsComposeV2Test() {
    private val first =
        AgentSelectorEntry(
            "a1".repeat(32),
            "Atlas",
            null,
            AgentStatus.Idle,
            AgentLab.OpenAi,
            listOf(
                choice("model", "Model", "gpt-6.2-sol"),
                choice("effort", "Reasoning effort", "high"),
                choice("mode", "Mode", "default"),
                choice("approval_policy", "Approval policy", "on-request"),
                choice("sandbox", "Sandbox", "workspaceWrite"),
            ),
            session = "one",
            targeted = true,
        )
    private val second =
        AgentSelectorEntry(
            "b2".repeat(32),
            "Robin",
            null,
            AgentStatus.Idle,
            AgentLab.Anthropic,
            listOf(
                choice("model", "Model", "sonnet", "claude"),
                choice("permission_mode", "Permission mode", "default", "claude"),
            ),
            session = "two",
        )

    @Test fun agentControls() = controls(first, "controls")

    @Test fun secondAgentControls() = controls(second, "second_agent")

    @Test fun models() = options(first, "model")

    @Test fun secondAgentModels() = options(second, "model", "second_models")

    @Test fun effort() = options(first, "effort")

    @Test fun mode() = options(first, "mode")

    @Test fun approval() = options(first, "approval_policy")

    @Test fun sandbox() = options(first, "sandbox")

    @Test fun permissions() = options(second, "permission_mode")

    @Test fun permissionsDark() = options(second, "permission_mode", "permissions_dark", dark = true)

    @Test fun permissionsRtl() = options(second, "permission_mode", "permissions_rtl", rtl = true)

    @Test fun detailsPermissions() {
        val sent = mutableListOf<AgentRequest>()
        render {
            Column {
                second.settings.forEach {
                    AgentSessionSettingControl(it.setting, AgentItemActions(second.name, true, onSend = { sent += it }))
                }
            }
        }
        composeRule.onNodeWithText("Permission mode").performClick()
        composeRule.onNode(hasSetTextAction()).assertDoesNotExist()
        capture("details_permissions")
        composeRule.onNodeWithText("plan").performClick()
        assertEquals(listOf(AgentRequest.Set("permission_mode", "plan", "Permission mode · plan")), sent)
    }

    /** The sheet grows and shrinks over several frames and a closing option cannot send a second request. */
    @Test fun modelChoicesChangeHeightGraduallyAndStopAcceptingInputOnClose() {
        val sent = mutableListOf<AgentRequest>()
        renderModel(motion = true, sent = sent)
        val setting = composeRule.onNodeWithTag("model-setting")
        val closed = setting.fetchSemanticsNode().size.height
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.onNodeWithText("Model").performClick()
            composeRule.mainClock.advanceTimeBy(80)
            val entering = setting.fetchSemanticsNode().size.height
            composeRule.mainClock.advanceTimeBy(320)
            val open = setting.fetchSemanticsNode().size.height
            assertTrue("$closed < $entering < $open", entering > closed && entering < open)
            val deep = composeRule.onNodeWithText("Deep")
            val retry = checkNotNull(deep.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            deep.performClick()
            composeRule.mainClock.advanceTimeBy(80)
            val leaving = setting.fetchSemanticsNode().size.height
            assertTrue("$closed < $leaving < $open", leaving > closed && leaving < open)
            composeRule.onNodeWithText("Deep").assertDoesNotExist()
            composeRule.onNodeWithText("Deep", useUnmergedTree = true).assertExists()
            composeRule.runOnIdle { retry() }
            composeRule.mainClock.advanceTimeBy(320)
            assertEquals(closed, setting.fetchSemanticsNode().size.height)
            assertEquals(listOf(AgentRequest.Set("model", "Deep", "Model · Deep")), sent)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /** Disabling motion removes the outgoing choices on the first frame. */
    @Test fun modelChoicesLeaveImmediatelyWithMotionDisabled() {
        renderModel(motion = false, sent = mutableListOf())
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.onNodeWithText("Model").performClick()
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.onNodeWithText("Deep").assertExists()
            composeRule.onNodeWithText("Model").performClick()
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.onNodeWithText("Deep", useUnmergedTree = true).assertDoesNotExist()
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /** Render the setting used by both the session in Activity and the Agent details sheet. */
    private fun renderModel(
        motion: Boolean,
        sent: MutableList<AgentRequest>,
    ) {
        val model = AgentSessionSetting("model", "Model", "Fast", options = listOf("Fast", "Deep"))
        render {
            CompositionLocalProvider(LocalConversationMotionEnabled provides motion) {
                Column(Modifier.testTag("model-setting")) {
                    AgentSessionSettingControl(model, AgentItemActions("Atlas", true, onSend = { sent += it }))
                }
            }
        }
        composeRule.waitForIdle()
    }

    /** Captures an agent's page of the composer menu with every changeable setting. */
    private fun controls(
        entry: AgentSelectorEntry,
        name: String,
    ) {
        render {
            AgentSelectorAgentPageContent(entry, onBack = {}, onSetting = {}, onDetails = {}, onTarget = {})
        }
        capture(name)
    }

    /** Captures one setting's choice list and checks that no text field opens for it. */
    private fun options(
        entry: AgentSelectorEntry,
        id: String,
        name: String = id,
        dark: Boolean = false,
        rtl: Boolean = false,
    ) {
        val setting = entry.quickSettings.single { it.setting.id == id }.setting
        render(dark, rtl) {
            AgentSelectorOptionsContent(entry.name, setting, onBack = {}, onChoose = {})
        }
        composeRule.onNode(hasSetTextAction()).assertDoesNotExist()
        capture(name)
    }

    /** Renders [content] in the screenshot theme, optionally dark or right-to-left at a larger font scale. */
    private fun render(
        dark: Boolean = false,
        rtl: Boolean = false,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = dark, rtl = rtl, fontScale = if (rtl) 1.3f else 1f) {
                Surface {
                    Box(Modifier.padding(16.dp).testTag("choices")) { content() }
                }
            }
        }
    }

    /** Saves the rendered choices as the `agent_choices_[name]` baseline. */
    private fun capture(name: String) {
        composeRule.onNodeWithTag("choices").captureRoboImage("src/test/snapshots/agent_choices_$name.png")
    }

    /** A changeable setting with no published list, read the way a session item's setting is. */
    private fun choice(
        id: String,
        label: String,
        value: String,
        harness: String = "codex",
    ): AgentSelectorSetting {
        val json = JSONObject().put("id", id).put("label", label).put("value", value)
        return AgentSelectorSetting(requireNotNull(parseAgentSetting(json, harness, null, null)), true)
    }
}
