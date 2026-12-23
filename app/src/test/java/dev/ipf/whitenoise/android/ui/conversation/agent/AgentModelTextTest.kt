package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The agent menu names each agent's exact model, and says so when the agent has not reported one yet (#6004). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class AgentModelTextTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** The list row has the reported name unchanged, beside the install's label, or says it is not reported yet. */
    @Test
    fun listRowsNameTheModelOrSayItIsNotReported() {
        show(
            entry("Codex", knownModel = "gpt-5.2-codex-max").copy(label = "Work laptop"),
            entry("Claude", settings = listOf(model("claude-opus-5-5-20260115", enabled = false))),
            entry("Hermes", status = null),
            entry("Gemini", status = null, loading = true),
            entry("Pi", status = null, loading = true, knownModel = "kimi-k3"),
        )
        listOf(
            "Work laptop · Ready · gpt-5.2-codex-max",
            "Ready · claude-opus-5-5-20260115",
            "Model not reported yet",
            "Loading…",
            "Loading… · kimi-k3",
        ).forEach { composeRule.onNodeWithText(it).assertIsDisplayed() }
    }

    /** One agent's page names the model in its header unless a Model row with a value does. */
    @Test
    fun headerNamesTheModelWhenNoRowDoes() {
        val shown = mutableStateOf(entry("Codex", settings = listOf(model(null))))
        composeRule.setContent { AgentSelectorMenuContent(listOf(shown.value), { _, _ -> }, onDetails = {}) }
        composeRule.onNodeWithText("Ready · Model not reported yet").assertIsDisplayed()

        shown.value = entry("Codex", settings = listOf(model(null)), knownModel = "gpt-5.2-codex")
        composeRule.onNodeWithText("Ready · gpt-5.2-codex").assertIsDisplayed()

        shown.value = entry("Codex", settings = listOf(model("gpt-5.2-codex")), knownModel = "gpt-5.2-codex")
        composeRule.onNodeWithText("Ready").assertIsDisplayed()
        composeRule.onNodeWithText("gpt-5.2-codex").assertIsDisplayed()
    }

    /** Shows the menu's agent list with [entries]. */
    private fun show(vararg entries: AgentSelectorEntry) {
        composeRule.setContent { AgentSelectorMenuContent(entries.toList(), { _, _ -> }, onDetails = {}) }
    }

    /** The Model setting with [value], which the viewer may change when [enabled]. */
    private fun model(
        value: String?,
        enabled: Boolean = true,
    ) = AgentSelectorSetting(AgentSessionSetting(AGENT_MODEL_SETTING_ID, "Model", value), enabled)

    /** One agent as its reads left it. */
    private fun entry(
        name: String,
        status: AgentStatus? = AgentStatus.Idle,
        loading: Boolean = false,
        settings: List<AgentSelectorSetting> = emptyList(),
        knownModel: String? = null,
    ) = AgentSelectorEntry(
        pubkeyHex = name,
        name = name,
        pictureUrl = null,
        status = status,
        lab = null,
        settings = settings,
        loading = loading,
        knownModel = knownModel,
    )
}
