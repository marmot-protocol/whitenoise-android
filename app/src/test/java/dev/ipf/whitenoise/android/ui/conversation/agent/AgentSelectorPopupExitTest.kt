package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodes
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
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
        renderPopup(expanded, settingEnabled) { value ->
            chosen = value
            settingEnabled.value = false
        }
        rule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG, useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Model").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG, useUnmergedTree = true).assertIsDisplayed()
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithText("deep").performClick()
            rule.mainClock.advanceTimeBy(100)
            rule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG, useUnmergedTree = true).assertExists()
            rule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG, useUnmergedTree = true).assertDoesNotExist()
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
        rule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG, useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG, useUnmergedTree = true).assertDoesNotExist()
    }

    /** Outgoing menu and options pages clear accessibility actions and ignore taps during page transitions. */
    @Test fun outgoingPagesClearSemanticsAndIgnoreTapsDuringTransitions() {
        val expanded = mutableStateOf(true)
        val settingEnabled = mutableStateOf(true)
        var detailsClicks = 0
        var chosen: String? = null
        renderPopup(expanded, settingEnabled, onDetails = { detailsClicks++ }) { value -> chosen = value }
        val menuPopup = rule.onAllNodes(isPopup()).onLast()
        val popupBounds = menuPopup.fetchSemanticsNode().boundsInRoot
        val detailsNode = rule.onNodeWithText("Agent details").fetchSemanticsNode()
        val detailsLocal = detailsNode.boundsInRoot.center - popupBounds.topLeft

        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithText("Model").performClick()
            rule.mainClock.advanceTimeBy(48)
            rule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG, useUnmergedTree = true).assertDoesNotExist()
            rule.onNodeWithText("Agent details").assertDoesNotExist()
            menuPopup.performTouchInput { click(detailsLocal) }
            rule.mainClock.advanceTimeBy(320)
            rule.waitForIdle()
            assertEquals("departing details row must not fire during page transition", 0, detailsClicks)
            assertEquals("departing details tap must not dismiss popup", true, expanded.value)
            rule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG, useUnmergedTree = true).assertIsDisplayed()

            val optionsPopup = rule.onAllNodes(isPopup()).onLast()
            val optionsPopupBounds = optionsPopup.fetchSemanticsNode().boundsInRoot
            val deepNode = rule.onNodeWithText("deep").fetchSemanticsNode()
            val deepLocal = deepNode.boundsInRoot.center - optionsPopupBounds.topLeft
            rule.onNodeWithText("Atlas · Model").performClick()
            rule.mainClock.advanceTimeBy(48)
            rule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG, useUnmergedTree = true).assertDoesNotExist()
            rule.onNodeWithText("deep").assertDoesNotExist()
            optionsPopup.performTouchInput { click(deepLocal) }
            rule.mainClock.advanceTimeBy(320)
            rule.waitForIdle()
            assertEquals("departing option row must not fire during back transition", null, chosen)
            assertEquals("departing option tap must not dismiss popup", true, expanded.value)
            rule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG, useUnmergedTree = true).assertIsDisplayed()
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    private fun renderPopup(
        expanded: MutableState<Boolean>,
        settingEnabled: MutableState<Boolean>,
        onDetails: () -> Unit = {},
        onChoose: (String) -> Unit,
    ) {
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
                        onSet = { _, _, value -> onChoose(value) },
                        onDetails = onDetails,
                    )
                }
            }
        }
        rule.waitForIdle()
    }
}
