package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.ipf.whitenoise.android.core.agent.AGENT_MODEL_SETTING_ID
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The agent menu shows each agent's short model name, and says so when none is reported yet (#6004). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class AgentModelTextTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** The list row has the short model name beside the install's label, or says it is not reported yet. */
    @Test
    fun listRowsNameTheModelOrSayItIsNotReported() {
        show(
            entry("Codex", knownModel = "GPT-5.2 Codex Max").copy(label = "Work laptop"),
            entry("Claude", settings = listOf(model("claude-opus-5-5-20260115", enabled = false))),
            entry("Hermes", status = null),
            entry("Gemini", status = null, loading = true),
            entry("Pi", status = null, loading = true, knownModel = "kimi-k3"),
        )
        listOf(
            "Work laptop · Ready · GPT-5.2 Codex Max",
            "Ready · Opus 5.5",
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

        shown.value = entry("Codex", settings = listOf(model(null)), knownModel = "GPT-5.2 Codex")
        composeRule.onNodeWithText("Ready · GPT-5.2 Codex").assertIsDisplayed()

        shown.value = entry("Codex", settings = listOf(model("gpt-5.2-codex")), knownModel = "GPT-5.2 Codex")
        composeRule.onNodeWithText("Ready").assertIsDisplayed()
        composeRule.onNodeWithText("GPT-5.2 Codex").assertIsDisplayed()
    }

    /** The app's words for a permission belong to its harness; any other's value shows as it was sent. */
    @Test
    fun permissionWordsBelongToTheirHarness() {
        fun setting(
            id: String,
            value: String,
            harness: String,
        ) = AgentSessionSetting(id, "Permissions", value, harness = harness)
        val shown = mutableMapOf<String, AgentOptionText>()
        composeRule.setContent {
            for (harness in listOf("claude-code", "claude", "codex", "other", "")) {
                shown["$harness mode"] = setting("permission_mode", "acceptEdits", harness).optionText("acceptEdits")
                shown["$harness sandbox"] = setting("sandbox", "readOnly", harness).optionText("readOnly")
            }
        }
        composeRule.waitForIdle()
        val asSent = shown.filterValues { it == AgentOptionText("acceptEdits") || it == AgentOptionText("readOnly") }
        val explained = shown - asSent.keys
        assertEquals(setOf("claude-code mode", "claude mode", "codex sandbox"), explained.keys)
        assertEquals(listOf("acceptEdits", "acceptEdits", "readOnly"), explained.values.map { it.exact })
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
