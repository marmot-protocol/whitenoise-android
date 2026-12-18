package dev.ipf.whitenoise.android.ui.conversation.agent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.v2.createComposeRule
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
import org.junit.Assert.assertTrue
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

    /** A page change must never expose the conversation behind the menu, even between the two heading fades. */
    @Test fun optionsAndBackKeepThePopupOpaqueBetweenPages() {
        renderPopup(mutableStateOf(true), mutableStateOf(true)) {}
        val popup = rule.onAllNodes(isPopup()).onLast()
        rule.mainClock.autoAdvance = false
        try {
            for (row in listOf("Model", "Atlas · Model")) {
                rule.onNodeWithText(row).performClick()
                repeat(20) { frame ->
                    rule.mainClock.advanceTimeByFrame()
                    val root = popup.fetchSemanticsNode().root as View
                    rule.runOnIdle {
                        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                        try {
                            root.draw(Canvas(bitmap))
                            val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 4)
                            assertEquals("Menu exposed the chat after $row on frame $frame", 255, Color.alpha(pixel))
                        } finally {
                            bitmap.recycle()
                        }
                    }
                }
            }
            rule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG, useUnmergedTree = true).assertIsDisplayed()
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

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

    /** A second tap during page entry must not activate a still invisible setting. */
    @Test fun incomingOptionIgnoresTapsUntilItsFadeRevealsIt() {
        val expanded = mutableStateOf(true)
        var chosen: String? = null
        renderPopup(expanded, mutableStateOf(true)) { chosen = it }
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithText("Model").performClick()
            rule.mainClock.advanceTimeBy(48)
            // Use the physical position of the composed but transparent row, bypassing accessibility lookup.
            val option = rule.onNodeWithText("deep", useUnmergedTree = true)
            option.performTouchInput { click() }
            rule.onNodeWithText("deep").assertDoesNotExist()
            rule.mainClock.advanceTimeBy(160)
            assertEquals(null, chosen)
            assertTrue(expanded.value)
            rule.onNodeWithText("deep").assertIsDisplayed()
            option.performTouchInput { click() }
            rule.mainClock.advanceTimeBy(320)
            assertEquals("deep", chosen)
            assertEquals(false, expanded.value)
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    /** Outgoing menu page clears accessibility actions and ignores taps outside the entering options page. */
    @Test fun outgoingMenuPageClearsSemanticsAndIgnoresTapsDuringTransition() {
        val expanded = mutableStateOf(true)
        val settingEnabled = mutableStateOf(true)
        var chosen: String? = null
        var detailsClicks = 0
        renderPopup(
            expanded = expanded,
            settingEnabled = settingEnabled,
            settings =
                listOf(
                    AgentSessionSetting(id = "model", label = "Model", value = "fast", options = listOf("fast")),
                    AgentSessionSetting(id = "effort", label = "Effort", value = "high", options = listOf("high")),
                ),
            onDetails = { detailsClicks++ },
        ) { value -> chosen = value }
        val menuPopup = rule.onAllNodes(isPopup()).onLast()

        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithText("Model").performClick()
            rule.mainClock.advanceTimeBy(48)
            rule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertDoesNotExist()
            rule.onNodeWithText("More settings").assertDoesNotExist()
            val popupBounds = menuPopup.fetchSemanticsNode().boundsInRoot
            val enteringBounds =
                rule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val tapLocal = departingOnlyLocalPoint(popupBounds, enteringBounds)
            menuPopup.performTouchInput { click(tapLocal) }
            assertEquals("departing-band tap must not select an incoming option", null, chosen)
            assertEquals("departing details row must not fire during page transition", 0, detailsClicks)
            assertEquals("departing details tap must not dismiss popup", true, expanded.value)
            rule.mainClock.advanceTimeBy(320)
            rule.waitForIdle()
            assertEquals("departing-band tap must keep chosen unset after settle", null, chosen)
            assertEquals("departing details row must stay unfired after settle", 0, detailsClicks)
            assertEquals("popup must remain open on options page after settle", true, expanded.value)
            rule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG, useUnmergedTree = true).assertIsDisplayed()
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    /** Outgoing options page clears accessibility actions and ignores taps during back transition. */
    @Test fun outgoingOptionsPageClearsSemanticsAndIgnoresTapsDuringBackTransition() {
        val expanded = mutableStateOf(true)
        val settingEnabled = mutableStateOf(true)
        var chosen: String? = null
        var detailsClicks = 0
        renderPopup(
            expanded = expanded,
            settingEnabled = settingEnabled,
            settings =
                listOf(
                    AgentSessionSetting(
                        id = "model",
                        label = "Model",
                        value = "fast",
                        options = listOf("fast", "balanced", "deep", "thorough", "max", "ultra"),
                    ),
                ),
            onDetails = { detailsClicks++ },
        ) { value -> chosen = value }
        rule.onNodeWithText("Model").performClick()
        rule.waitForIdle()
        val optionsPopup = rule.onAllNodes(isPopup()).onLast()

        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithText("Atlas · Model").performClick()
            rule.mainClock.advanceTimeBy(48)
            rule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG).assertDoesNotExist()
            rule.onNodeWithText("ultra").assertDoesNotExist()
            val popupBounds = optionsPopup.fetchSemanticsNode().boundsInRoot
            val enteringBounds =
                rule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val tapLocal = departingOnlyLocalPoint(popupBounds, enteringBounds)
            optionsPopup.performTouchInput { click(tapLocal) }
            assertEquals("departing option row must not fire during back transition", null, chosen)
            assertEquals("departing-band tap must not fire incoming details row", 0, detailsClicks)
            assertEquals("departing option tap must not dismiss popup", true, expanded.value)
            rule.mainClock.advanceTimeBy(320)
            rule.waitForIdle()
            assertEquals("departing option must remain unset after settle", null, chosen)
            assertEquals("incoming details row must remain unfired after settle", 0, detailsClicks)
            assertEquals("popup must remain open on menu page after settle", true, expanded.value)
            rule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG, useUnmergedTree = true).assertIsDisplayed()
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    /** Clearing the mention from an agent page updates immediately and keeps the outgoing row through exit only. */
    @Test fun clearingMentionKeepsTheCheckedRowThroughExitOnly() {
        val expanded = mutableStateOf(true)
        val targeted = mutableStateOf(true)
        renderMultiAgentPopup(
            expanded = expanded,
            onTarget = { targeted.value = false },
            onDetails = {},
            onChoose = {},
            targeted = targeted,
        )
        val menu = rule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG, useUnmergedTree = true)
        val targetedRootHeight = menu.fetchSemanticsNode().size.height
        val nova = "b".repeat(64)
        val row = rule.onNodeWithTag("$AGENT_SELECTOR_AGENT_ROW_TAG_PREFIX.$nova")
        row.assertIsOn()
        rule.onNodeWithTag("$AGENT_SELECTOR_AGENT_OPEN_TAG_PREFIX.$nova").performClick()
        rule.waitForIdle()
        val target = rule.onNodeWithTag(AGENT_SELECTOR_TARGET_ROW_TAG, useUnmergedTree = true)
        val pageHeight = menu.fetchSemanticsNode().size.height
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag(AGENT_SELECTOR_TARGET_ROW_TAG).assertIsOn().performClick()
            rule.mainClock.advanceTimeBy(80)
            assertEquals(false, targeted.value)
            assertEquals(false, expanded.value)
            target.assertIsOn()
            assertEquals(pageHeight, menu.fetchSemanticsNode().size.height)
            rule.onNodeWithTag(AGENT_SELECTOR_TARGET_ROW_TAG).assertDoesNotExist()
            rule.mainClock.advanceTimeBy(360)
            target.assertDoesNotExist()
        } finally {
            rule.mainClock.autoAdvance = true
        }
        rule.runOnIdle { expanded.value = true }
        rule.waitForIdle()
        menu.assertIsDisplayed()
        target.assertDoesNotExist()
        row.assertIsOff()
        assertTrue(menu.fetchSemanticsNode().size.height < targetedRootHeight)
    }

    /** Multi-agent drill-in guards the intermediate agent page's mention row and clears departing options on Back. */
    @Test fun outgoingIntermediateAgentPageMentionRowAndOptionsBackAreGuarded() {
        val expanded = mutableStateOf(true)
        var targetedAgent: String? = null
        var chosen: String? = null
        var detailsClicks = 0
        renderMultiAgentPopup(
            expanded = expanded,
            onTarget = { entry -> targetedAgent = entry.pubkeyHex },
            onDetails = { detailsClicks++ },
            onChoose = { value -> chosen = value },
        )
        rule.onNodeWithTag("$AGENT_SELECTOR_AGENT_OPEN_TAG_PREFIX.${"a".repeat(64)}").performClick()
        assertEquals("the open arrow must not change the target", null, targetedAgent)
        rule.waitForIdle()
        rule.onNodeWithTag(AGENT_SELECTOR_TARGET_ROW_TAG, useUnmergedTree = true).assertIsDisplayed()
        val popup = rule.onAllNodes(isPopup()).onLast()
        val agentPopupBounds = popup.fetchSemanticsNode().boundsInRoot
        val mentionBounds =
            rule.onNodeWithTag(AGENT_SELECTOR_TARGET_ROW_TAG, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val mentionLocalY = mentionBounds.center.y - agentPopupBounds.top

        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithText("Model").performClick()
            rule.mainClock.advanceTimeBy(16)
            rule.onNodeWithTag(AGENT_SELECTOR_TARGET_ROW_TAG).assertDoesNotExist()
            rule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertDoesNotExist()
            rule.onNodeWithText("More settings").assertDoesNotExist()
            val midPopupBounds = popup.fetchSemanticsNode().boundsInRoot
            val enteringOptionsBounds =
                rule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val mentionTapLocal =
                departingRowLocalPoint(midPopupBounds, enteringOptionsBounds, mentionLocalY)
            popup.performTouchInput { click(mentionTapLocal) }
            assertEquals("departing mention row must not toggle target during transition", null, targetedAgent)
            assertEquals("departing mention tap must not select an option", null, chosen)
            assertEquals("departing mention tap must not open details", 0, detailsClicks)
            assertEquals("departing mention tap must keep popup open", true, expanded.value)
            rule.mainClock.advanceTimeBy(320)
            rule.waitForIdle()
            assertEquals("target must remain unset after settle", null, targetedAgent)
            assertEquals("options page must remain open after settle", true, expanded.value)
            rule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG, useUnmergedTree = true).assertIsDisplayed()

            rule.onNodeWithText("Atlas · Model").performClick()
            rule.mainClock.advanceTimeBy(48)
            rule.onNodeWithTag(AGENT_SELECTOR_OPTIONS_TAG).assertDoesNotExist()
            rule.onNodeWithText("deep").assertDoesNotExist()
            rule.mainClock.advanceTimeBy(320)
            rule.waitForIdle()
            rule.onNodeWithTag(AGENT_SELECTOR_TARGET_ROW_TAG, useUnmergedTree = true).assertIsDisplayed()
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    /** Picks a popup-local point on the departing row at [preferredLocalY] left of [enteringBounds], or uncovered. */
    private fun departingRowLocalPoint(
        popupBounds: Rect,
        enteringBounds: Rect,
        preferredLocalY: Float,
    ): Offset {
        val leftGap = enteringBounds.left - popupBounds.left
        return if (leftGap > MIN_DEPARTING_BAND_PX && preferredLocalY in 4f..(popupBounds.height - 4f)) {
            Offset(leftGap / 2f, preferredLocalY)
        } else {
            departingOnlyLocalPoint(popupBounds, enteringBounds)
        }
    }

    /** Picks a popup-local point inside the departing page's live band outside [enteringBounds]. */
    private fun departingOnlyLocalPoint(
        popupBounds: Rect,
        enteringBounds: Rect,
    ): Offset {
        val belowGap = popupBounds.bottom - enteringBounds.bottom
        val aboveGap = enteringBounds.top - popupBounds.top
        assertTrue(
            "departing page must expose an uncovered band inside popup=$popupBounds outside entering=$enteringBounds",
            belowGap > MIN_DEPARTING_BAND_PX || aboveGap > MIN_DEPARTING_BAND_PX,
        )
        val rootY =
            if (belowGap >= aboveGap) {
                enteringBounds.bottom + belowGap / 2f
            } else {
                popupBounds.top + aboveGap / 2f
            }
        return Offset(popupBounds.width / 2f, rootY - popupBounds.top)
    }

    private fun renderPopup(
        expanded: MutableState<Boolean>,
        settingEnabled: MutableState<Boolean>,
        settings: List<AgentSessionSetting> =
            listOf(
                AgentSessionSetting(id = "model", label = "Model", value = "fast", options = listOf("fast", "deep")),
            ),
        onDetails: (String?) -> Unit = {},
        onChoose: (String) -> Unit,
    ) {
        rule.setContent {
            val allSettings =
                settings.map { setting ->
                    AgentSelectorSetting(setting = setting, enabled = settingEnabled.value)
                }
            val entry =
                AgentSelectorEntry(
                    pubkeyHex = "a".repeat(64),
                    name = "Atlas",
                    pictureUrl = null,
                    status = null,
                    lab = null,
                    settings = allSettings,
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

    private fun renderMultiAgentPopup(
        expanded: MutableState<Boolean>,
        onTarget: (AgentSelectorEntry) -> Unit,
        onDetails: (String?) -> Unit,
        onChoose: (String) -> Unit,
        targeted: MutableState<Boolean>? = null,
    ) {
        rule.setContent {
            val atlasSettings =
                listOf(
                    AgentSelectorSetting(
                        AgentSessionSetting(
                            id = "model",
                            label = "Model",
                            value = "fast",
                            options = listOf("fast", "deep"),
                        ),
                        enabled = true,
                    ),
                    AgentSelectorSetting(
                        AgentSessionSetting(id = "effort", label = "Effort", value = "high", options = listOf("high")),
                        enabled = true,
                    ),
                )
            val entries =
                listOf(
                    AgentSelectorEntry(
                        pubkeyHex = "a".repeat(64),
                        name = "Atlas",
                        pictureUrl = null,
                        status = null,
                        lab = null,
                        settings = atlasSettings,
                        session = "sess-1",
                    ),
                    AgentSelectorEntry(
                        pubkeyHex = "b".repeat(64),
                        name = "Nova",
                        pictureUrl = null,
                        status = null,
                        lab = null,
                        settings = emptyList(),
                        session = "sess-2",
                        targeted = targeted?.value == true,
                    ),
                )
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                    AgentSelectorPopup(
                        entries = entries,
                        expanded = expanded.value,
                        anchor = { IntRect(20, 620, 120, 668) },
                        onDismiss = { expanded.value = false },
                        onSet = { _, _, value -> onChoose(value) },
                        onDetails = onDetails,
                        onTarget = onTarget,
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    private companion object {
        const val MIN_DEPARTING_BAND_PX = 8f
    }
}
