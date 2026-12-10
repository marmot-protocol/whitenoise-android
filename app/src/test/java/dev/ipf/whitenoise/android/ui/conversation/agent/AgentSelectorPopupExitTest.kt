package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.IntRect
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Choosing an option keeps the options page through popup exit even when sending disables the setting. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class AgentSelectorPopupExitTest {
    @get:Rule val rule = createComposeRule()

    /** Disabling the setting inside onSet must not flash back to the agents list before exit ends. */
    @Test fun pickingAnOptionRetainsOptionsThroughExitAndReopensOnAgentsList() {
        val expanded = mutableStateOf(true)
        val settingEnabled = mutableStateOf(true)
        var chosen: String? = null
        rule.setContent {
            val setting =
                AgentSessionSetting(
                    id = "model",
                    label = "Model",
                    value = "fast",
                    options = listOf("fast", "deep"),
                )
            val entry =
                AgentSelectorEntry(
                    pubkeyHex = "a".repeat(64),
                    name = "Atlas",
                    pictureUrl = null,
                    status = null,
                    lab = null,
                    settings = listOf(AgentSelectorSetting(setting = setting, enabled = settingEnabled.value)),
                    session = "sess-1",
                )
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                    AgentSelectorPopup(
                        entries = listOf(entry),
                        expanded = expanded.value,
                        anchor = { IntRect(20, 620, 120, 668) },
                        onDismiss = { expanded.value = false },
                        onSet = { _, _, value ->
                            chosen = value
                            settingEnabled.value = false
                        },
                        onDetails = {},
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertIsDisplayed()
        rule.onNodeWithText("Model").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG).assertIsDisplayed()
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithText("deep").performClick()
            rule.mainClock.advanceTimeBy(100)
            rule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG).assertExists()
            rule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertDoesNotExist()
            rule.mainClock.advanceTimeBy(360)
            rule.waitForIdle()
            assertEquals("deep", chosen)
            assertEquals(false, expanded.value)
        } finally {
            rule.mainClock.autoAdvance = true
        }
        rule.runOnIdle {
            settingEnabled.value = true
            expanded.value = true
        }
        rule.waitForIdle()
        rule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertIsDisplayed()
        rule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG).assertDoesNotExist()
    }
}
