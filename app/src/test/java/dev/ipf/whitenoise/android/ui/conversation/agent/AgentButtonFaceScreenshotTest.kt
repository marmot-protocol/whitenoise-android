package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.setFeatureShotSurface
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * The collapsed agent button's faces on a narrow phone, and its 1.5 s hold driven on the test clock. Each timing test
 * checks every step, so a change to the hold order or deadline fails here.
 */
@Config(qualifiers = "w320dp-h640dp-xhdpi")
class AgentButtonFaceScreenshotTest : ShotsComposeV2Test() {
    /** Single, idle-multiple, working-multiple, targeted, target-behind and same-lab faces in the light theme. */
    @Test fun statesLight() = recordStates(dark = false, rtl = false, fontScale = 1f, "light")

    /** The same faces in AMOLED, right-to-left and a large font: the rear mark and its cut move to the other side. */
    @Test fun statesAmoledRtlLarge() = recordStates(dark = true, rtl = true, fontScale = 1.3f, "amoled_rtl_large")

    /** Same-lab, same-initial, same-color pair across front, behind, target and color fallback (light). */
    @Test fun sameLabPairLight() = recordPair(dark = false, rtl = false, fontScale = 1f, "light")

    /** The same same-lab pair in AMOLED, right-to-left and a large font. */
    @Test fun sameLabPairAmoledRtlLarge() = recordPair(dark = true, rtl = true, fontScale = 1.3f, "amoled_rtl_large")

    /** The front agent stays for 1.5 s after it stops, then the button falls back to the shared mark. */
    @Test fun frontHoldEndsAtItsDeadline() {
        var entries by mutableStateOf(listOf(codexWorking, claude))
        setSelector { entries }
        assertButton("Codex, working. Agent options")

        composeRule.mainClock.autoAdvance = false
        Snapshot.withMutableSnapshot { entries = listOf(codex, claude) }
        composeRule.mainClock.advanceTimeBy(BEFORE_HOLD_ENDS_MILLIS)
        assertButton("Codex, ready. Agent options")

        composeRule.mainClock.advanceTimeBy(HOLD_END_MARGIN_MILLIS)
        assertButton("2 agents in this chat. Agent options")
    }

    /** An agent that resumes within its hold keeps the front, even though another worker is listed first. */
    @Test fun resumingCancelsThePendingRelease() {
        var entries by mutableStateOf(listOf(codexWorking, claude))
        setSelector { entries }
        Snapshot.withMutableSnapshot { entries = listOf(claudeWorking, codexWorking) }
        composeRule.waitForIdle()
        assertButton("Codex, working. Agent options. Also working: Claude Code")

        composeRule.mainClock.autoAdvance = false
        Snapshot.withMutableSnapshot { entries = listOf(claudeWorking, codex) }
        composeRule.mainClock.advanceTimeBy(STEP_MILLIS)
        assertButton("Codex, ready. Agent options. Also working: Claude Code")

        Snapshot.withMutableSnapshot { entries = listOf(claudeWorking, codexWorking) }
        composeRule.mainClock.advanceTimeBy(STEP_MILLIS)
        assertButton("Codex, working. Agent options. Also working: Claude Code")
    }

    /** When the front's hold ends while the rear agent pauses, the rear agent moves to the front until its own ends. */
    @Test fun staggeredPausesKeepAnAgentShown() {
        var entries by mutableStateOf(listOf(codexWorking, claudeWorking))
        setSelector { entries }
        assertButton("Codex, working. Agent options. Also working: Claude Code")

        composeRule.mainClock.autoAdvance = false
        Snapshot.withMutableSnapshot { entries = listOf(codex, claudeWorking) }
        composeRule.mainClock.advanceTimeBy(STEP_MILLIS)
        assertButton("Codex, ready. Agent options. Also working: Claude Code")
        assertRearMark(shown = true)

        Snapshot.withMutableSnapshot { entries = listOf(codex, claude) }
        composeRule.mainClock.advanceTimeByFrame()
        assertButton("Codex, ready. Agent options")
        assertRearMark(shown = true)

        composeRule.mainClock.advanceTimeBy(STEP_MILLIS)
        assertButton("Claude Code, ready. Agent options")
        assertRearMark(shown = false)

        composeRule.mainClock.advanceTimeBy(PAST_HOLD_END_MILLIS)
        assertButton("2 agents in this chat. Agent options")
    }

    /** With the front agent held steady, a new mention target changes TalkBack without moving either logo. */
    @Test fun targetingRearAgentChangesDescriptionOnly() {
        var targeted by mutableStateOf(false)
        composeRule.setFeatureShotSurface(darkTheme = false) {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides false) {
                val face =
                    agentButtonFace(
                        entries = listOf(codexWorking, claudeWorking.copy(targeted = targeted)),
                        held = codexWorking.pubkeyHex,
                    )
                AgentSelectorButton(face, expanded = false, onClick = {}, agentCount = 2)
            }
        }
        val button = composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG)
        val workers = "Codex, working. Agent options. Also working: Claude Code"
        assertButton(workers)
        val before = button.captureToImage().asAndroidBitmap()
        composeRule.runOnIdle { targeted = true }
        assertButton("$workers. Your messages mention Claude Code")
        assertTrue("Targeting changed the stacked marks", before.sameAs(button.captureToImage().asAndroidBitmap()))
    }

    /** The working agent behind a held front mark still breathes while targeted. */
    @Test fun targetedRearMarkBreathes() {
        val face =
            agentButtonFace(
                entries = listOf(codexWorking, claudeWorking.copy(targeted = true)),
                held = codexWorking.pubkeyHex,
            )
        composeRule.mainClock.autoAdvance = false
        composeRule.setFeatureShotSurface(darkTheme = false) {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                Box(Modifier.padding(8.dp)) {
                    AgentSelectorButton(face, expanded = false, onClick = {}, agentCount = 2)
                }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        val atStart =
            composeRule
                .onNodeWithTag(AGENT_SELECTOR_ALSO_WORKING_TAG, useUnmergedTree = true)
                .captureToImage()
                .asAndroidBitmap()
        composeRule.mainClock.advanceTimeBy(BREATH_HALF_PERIOD_MILLIS)
        val atHalfPeriod =
            composeRule
                .onNodeWithTag(AGENT_SELECTOR_ALSO_WORKING_TAG, useUnmergedTree = true)
                .captureToImage()
                .asAndroidBitmap()

        // Pixels inside the rear avatar's upper-left quadrant (away from the bottom-right cutout) must change.
        var changedAvatarPixels = 0
        for (y in 0 until atStart.height / 2) {
            for (x in 0 until atStart.width / 2) {
                if (atStart.getPixel(x, y) != atHalfPeriod.getPixel(x, y)) changedAvatarPixels++
            }
        }
        assertTrue("Rear avatar pixels must breathe across half a breath period", changedAvatarPixels > 0)
    }

    /** Records each face the issue lists side by side. */
    private fun recordStates(
        dark: Boolean,
        rtl: Boolean,
        fontScale: Float,
        suffix: String,
    ) {
        val reviewer = entry("Claude Reviewer", "d4", AgentLab.Anthropic, AgentStatus.Working)
        val claudeTargetedWorking = claudeWorking.copy(targeted = true)
        val faces =
            listOf(
                agentButtonFace(listOf(codexWorking)),
                agentButtonFace(listOf(codex, claude)),
                agentButtonFace(listOf(codexWorking, claudeWorking)),
                agentButtonFace(listOf(codex, claude.copy(targeted = true))),
                agentButtonFace(listOf(codexWorking, claudeTargetedWorking), held = codexWorking.pubkeyHex),
                agentButtonFace(listOf(claudeWorking, reviewer)),
            )
        composeRule.setFeatureShotSurface(darkTheme = dark, amoled = dark, fontScale = fontScale, rtl = rtl) {
            Row(Modifier.padding(8.dp).testTag(TAG)) {
                faces.forEachIndexed { index, face ->
                    AgentSelectorButton(face, expanded = false, onClick = {}, agentCount = if (index == 0) 1 else 2)
                }
            }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/agent_button_states_$suffix.png")
    }

    /** Records same-lab, same-initial, same-color agents across front, behind, target and color fallback. */
    private fun recordPair(
        dark: Boolean,
        rtl: Boolean,
        fontScale: Float,
        suffix: String,
    ) {
        // Keys "b2" and "22" hash to the same AvatarPalette color, so marks must differ without relying on key hash.
        val code = entry("Claude Code", "b2", AgentLab.Anthropic, AgentStatus.Working)
        val reviewer = entry("Claude Reviewer", "22", AgentLab.Anthropic, AgentStatus.Working)
        val coder = entry("Claude Coder", "22", AgentLab.Anthropic, AgentStatus.Working)
        val faces =
            listOf(
                agentButtonFace(listOf(code, reviewer), held = code.pubkeyHex),
                agentButtonFace(listOf(code, reviewer), held = reviewer.pubkeyHex),
                agentButtonFace(
                    listOf(
                        code.copy(status = AgentStatus.Idle, targeted = true),
                        reviewer.copy(status = AgentStatus.Idle),
                    ),
                ),
                agentButtonFace(listOf(reviewer, code.copy(targeted = true)), held = reviewer.pubkeyHex),
                agentButtonFace(listOf(code, coder), held = code.pubkeyHex),
            )
        composeRule.setFeatureShotSurface(darkTheme = dark, amoled = dark, fontScale = fontScale, rtl = rtl) {
            Row(Modifier.padding(8.dp).testTag(TAG)) {
                faces.forEach { face ->
                    AgentSelectorButton(face, expanded = false, onClick = {}, agentCount = 2)
                }
            }
        }
        composeRule
            .onNodeWithTag(TAG)
            .captureRoboImage("src/test/snapshots/agent_button_same_lab_pair_$suffix.png")
    }

    /** Shows the live selector for whatever [entries] returns, so tests can change the agents between clock steps. */
    private fun setSelector(entries: () -> List<AgentSelectorEntry>) {
        composeRule.setFeatureShotSurface(darkTheme = false) {
            Box(Modifier.padding(top = 560.dp, start = 16.dp)) {
                AgentComposerSelector(entries(), onSet = { _, _, _ -> }, onDetails = {})
            }
        }
    }

    /** Asserts the button's TalkBack label. */
    private fun assertButton(description: String) {
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).assertContentDescriptionEquals(description)
    }

    /** Asserts whether the smaller rear mark is drawn. */
    private fun assertRearMark(shown: Boolean) {
        val rear = composeRule.onNodeWithTag(AGENT_SELECTOR_ALSO_WORKING_TAG, useUnmergedTree = true)
        if (shown) rear.assertExists() else rear.assertDoesNotExist()
    }

    private companion object {
        const val TAG = "agent-button-face"

        /** One step of a staggered pause: two of them pass the 1.5 s hold. */
        const val STEP_MILLIS = 1_000L

        /** Just short of the 1.5 s hold. */
        const val BEFORE_HOLD_ENDS_MILLIS = 1_400L

        /** From just short of the hold's end to just past it. */
        const val HOLD_END_MARGIN_MILLIS = 200L

        /** Enough to pass the end of any hold still running. */
        const val PAST_HOLD_END_MILLIS = 2_000L

        /** Half of one full reverse-repeating breath cycle (high alpha at 0 ms -> low alpha at 2000 ms). */
        const val BREATH_HALF_PERIOD_MILLIS = 2_000L

        val codex = entry("Codex", "a1", AgentLab.OpenAi, AgentStatus.Idle)
        val claude = entry("Claude Code", "b2", AgentLab.Anthropic, AgentStatus.Idle)
        val codexWorking = codex.copy(status = AgentStatus.Working)
        val claudeWorking = claude.copy(status = AgentStatus.Working)

        /** An agent named [name] from [lab] whose key repeats [keyByte]. */
        fun entry(
            name: String,
            keyByte: String,
            lab: AgentLab,
            status: AgentStatus,
        ) = AgentSelectorEntry(
            pubkeyHex = keyByte.repeat(32),
            name = name,
            pictureUrl = null,
            status = status,
            lab = lab,
            settings = emptyList(),
        )
    }
}
