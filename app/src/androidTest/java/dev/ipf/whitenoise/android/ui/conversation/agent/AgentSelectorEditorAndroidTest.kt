package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.core.agent.addressedToAgent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The keyboard-safe popup must hand input to the dialog without editing the message underneath. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class AgentSelectorEditorAndroidTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun editEffortThenAddressDraftToSecondAgent() {
        val draft = TextFieldState("Continue")
        val target = AgentMessageTarget(TargetAgent("aa", "npub1first"))
        val requests = mutableListOf<Triple<String, String, String>>()
        val agents = listOf(agent("aa", "First"), agent("bb", "Second"))
        composeRule.setContent {
            WhiteNoiseTheme {
                Column(Modifier.padding(32.dp)) {
                    BasicTextField(state = draft, modifier = Modifier.testTag("draft"))
                    AgentComposerSelector(
                        entries = agents.map { it.copy(targeted = target.targets(it.pubkeyHex)) },
                        onSet = { entry, setting, value -> requests += Triple(entry.pubkeyHex, setting.id, value) },
                        onDetails = {},
                        onTarget = { target.toggle(it.pubkeyHex, "npub1second") },
                    )
                }
            }
        }

        fun openSecond() {
            composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
            composeRule.onNodeWithText("Second").performClick()
        }

        composeRule.onNodeWithTag("draft").performClick()
        openSecond()
        composeRule.onNodeWithText("Reasoning effort").performClick()
        val field = composeRule.onNode(hasSetTextAction() and !hasTestTag("draft"))
        field.performClick().assertIsFocused().performTextReplacement("high")
        composeRule.onNodeWithText(composeRule.activity.getString(R.string.agent_session_apply)).performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(Triple("bb", "effort", "high")), requests)
            assertEquals("aa", target.agent?.pubkeyHex)
            assertEquals("Continue", draft.text.toString())
        }
        openSecond()
        composeRule.onNodeWithTag(AGENT_SELECTOR_TARGET_ROW_TAG).performClick()
        composeRule.runOnIdle {
            assertEquals("bb", target.agent?.pubkeyHex)
            assertEquals("@npub1second Continue", addressedToAgent(draft.text.toString(), target.agent?.npub))
        }
    }

    private fun agent(
        key: String,
        name: String,
    ) = AgentSelectorEntry(
        pubkeyHex = key,
        name = name,
        pictureUrl = null,
        status = AgentStatus.Idle,
        lab = null,
        session = "shared",
        settings = listOf(AgentSelectorSetting(AgentSessionSetting("effort", "Reasoning effort", "low"), true)),
    )
}
