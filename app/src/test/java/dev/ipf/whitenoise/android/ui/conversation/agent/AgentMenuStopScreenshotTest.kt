package dev.ipf.whitenoise.android.ui.conversation.agent

import android.content.Context
import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.state.AgentRequestStatus
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** Stop in the composer's agent menu: one per working agent, and nothing in its place once the turn ends (#6533). */
@Config(qualifiers = "en-rUS-w360dp-h800dp-xhdpi")
class AgentMenuStopScreenshotTest : ShotsComposeV2Test() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val stopped = mutableListOf<Pair<String, AgentRequest>>()

    /** Two working agents each have a Stop; the ready one has none. */
    @Test fun twoWorkingLight() = record("agent_menu_stop_two_light", listOf(codex(), claude(), ready))

    /** The same menu on AMOLED black, right to left, at double font scale. */
    @Test fun twoWorkingAmoledLargeRtl() {
        val agents = listOf(codex(), claude(), ready)
        record("agent_menu_stop_two_amoled_large_rtl", agents, amoled = true, rtlLarge = true)
    }

    /** With one agent the Stop sits in the menu's header. */
    @Test fun oneWorkingAmoled() = record("agent_menu_stop_one_amoled", listOf(codex()), amoled = true)

    /** A pending Stop reads Stopping, and an unanswered one says so and can be tried again. */
    @Test fun stoppingAndUnansweredAmoled() =
        record(
            "agent_menu_stop_pending_amoled",
            listOf(codex(status = AgentRequestStatus.AwaitingAgent), claude(noResponse = true)),
            amoled = true,
        )

    /** Nothing in the chat offers Stop; two taps from it stop the one agent, in a target of at least 48 dp. */
    @Test fun twoTapsStopTheOnlyAgent() {
        open(listOf(codex()), expand = false)
        composeRule.onNodeWithContentDescription(stopText("Codex")).assertDoesNotExist()
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        composeRule
            .onNodeWithContentDescription(stopText("Codex"))
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        assertEquals(listOf("Codex" to AgentRequest.Interrupt(context.getString(R.string.agent_turn_stop))), stopped)
    }

    /** With several working agents each Stop reaches its own agent, in the list and on that agent's page. */
    @Test fun eachStopReachesItsOwnAgent() {
        open(listOf(codex(), claude()))
        composeRule.onNodeWithContentDescription(stopText("Claude Code")).performClick()
        assertEquals(listOf("Claude Code"), stopped.map { it.first })
        composeRule.onNodeWithText("Codex").performClick()
        composeRule.onNodeWithContentDescription(stopText("Claude Code")).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(stopText("Codex")).performClick()
        assertEquals(listOf("Claude Code", "Codex"), stopped.map { it.first })
    }

    /** A turn that ends while the menu is open takes its Stop away, and a tap already on its way does nothing. */
    @Test fun aTurnEndingLeavesNothingWhereStopWas() {
        val targets = mutableListOf<String>()
        var entries by mutableStateOf(listOf(codex(), claude()))
        open({ entries }, onTarget = { targets += it.name })
        val place = composeRule.onNodeWithContentDescription(stopText("Codex")).fetchSemanticsNode().boundsInRoot
        val others = { listOf(mentionBounds(CODEX), mentionBounds(CLAUDE), rowBounds(CODEX), rowBounds(CLAUDE)) }
        val before = others()

        entries = listOf(codex().idle(), claude())
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription(stopText("Codex")).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(stopText("Claude Code")).assertExists()
        assertEquals("nothing else moved", before, others())

        val menu = composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG)
        val origin = menu.fetchSemanticsNode().boundsInRoot.topLeft
        menu.performTouchInput { click(place.center - origin) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(rowTag(CLAUDE)).assertExists()
        assertEquals("no Stop was sent", emptyList<Any>(), stopped)
        assertEquals("no agent was addressed", emptyList<String>(), targets)
    }

    /** A turn that starts while the list is open moves nothing, so a tap on its way to @ cannot land on Stop. */
    @Test fun aTurnStartingMovesNothingInTheList() = assertAStartingTurnMovesNothing("Codex")

    /** The same for a name that fits on one line only when no place is kept for Stop. */
    @Test fun aTurnStartingMovesNothingBesideALongName() = assertAStartingTurnMovesNothing("Codex for Code Reviews")

    /** The same with double font size, right to left. */
    @Test fun aTurnStartingMovesNothingInTheListLargeRtl() {
        assertAStartingTurnMovesNothing("Codex", fontScale = 2f, rtl = true)
    }

    /** With one agent every row of its menu stays where it was as well, also when its name needs the width of Stop. */
    @Test fun aTurnStartingMovesNoRowOfTheOnlyAgent() {
        val agent = codex().copy(name = "Codex for Careful Code Reviews")
        var entries by mutableStateOf(listOf(agent.idle()))
        open({ entries }, onTarget = {})
        val rows = {
            listOf(AGENT_SELECTOR_MENU_TAG, AGENT_SELECTOR_TARGET_ROW_TAG).map(::bounds) +
                listOf("Model", context.getString(R.string.agent_selector_details)).map {
                    composeRule.onNodeWithText(it).fetchSemanticsNode().boundsInRoot
                }
        }
        val before = rows()
        entries = listOf(agent)
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription(stopText("Codex")).assertExists()
        assertEquals(before, rows())
    }

    /** A turn that ends after an unanswered Stop drops the retry note without moving the rows above it. */
    @Test fun aSettledRetryKeepsEveryRowInPlace() {
        var entries by mutableStateOf(listOf(codex(), claude(noResponse = true)))
        open({ entries }, onTarget = {}, fontScale = 2f)
        composeRule
            .onNodeWithText(context.getString(R.string.agent_request_unanswered), substring = true)
            .assertExists()
        val places = { listOf(mentionBounds(CODEX), rowBounds(CODEX), mentionBounds(CLAUDE), rowBounds(CLAUDE)) }
        val before = places()
        entries = listOf(codex(), claude().idle())
        composeRule.waitForIdle()
        composeRule
            .onNodeWithText(context.getString(R.string.agent_request_unanswered), substring = true)
            .assertDoesNotExist()
        assertEquals(before, places())
    }

    /**
     * With double font size the lowest of several working agents goes through every step of a Stop and ends its turn.
     * Its line needs more or less room each time, and no button or row of the open menu moves on the screen.
     */
    @Test fun everyStepOfTheLowestStopMovesNothingLargeText() = assertStepsMoveNothing(rtl = false)

    /** The same, right to left. */
    @Test fun everyStepOfTheLowestStopMovesNothingLargeTextRtl() = assertStepsMoveNothing(rtl = true)

    /** The only agent's menu keeps its width, so Stop stays in place while its line changes from short to long. */
    @Test fun theOnlyAgentsStopStaysInPlaceWhileItsLineChanges() {
        var entries by mutableStateOf(listOf(codex()))
        open({ entries }, onTarget = {})
        val places = { listOf(stopTag(CODEX), AGENT_SELECTOR_TARGET_ROW_TAG, AGENT_SELECTOR_MENU_TAG).map(::onScreen) }
        val before = places()
        for ((step, entry) in steps(codex()).filter { it.second.stop != null }) {
            entries = listOf(entry)
            composeRule.waitForIdle()
            assertEquals(step, before, places())
        }
    }

    /** A prompt restriction that arrives while the menu is open stays in sight beside what Stop says. */
    @Test fun aRestrictionStaysInSightWhileStopping() {
        var entries by mutableStateOf(listOf(codex()))
        open({ entries }, onTarget = {})
        assertRestrictionStays { entries = listOf(it) }
        val menu = composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG)
        menu.captureRoboImage("src/test/snapshots/agent_menu_stop_restricted_light.png")
    }

    /** The same on the page of one of several agents. */
    @Test fun aRestrictionStaysInSightWhileStoppingOnAnAgentsPage() {
        var entries by mutableStateOf(listOf(codex(), claude()))
        open({ entries }, onTarget = {})
        composeRule.onNodeWithTag(rowTag(CODEX)).performClick()
        composeRule.waitForIdle()
        assertRestrictionStays { entries = listOf(it, claude()) }
    }

    /** The same with double font size, right to left, where the words need the most room. */
    @Test fun aRestrictionStaysInSightWhileStoppingLargeRtl() {
        var entries by mutableStateOf(listOf(codex()))
        open({ entries }, onTarget = {}, fontScale = 2f, rtl = true)
        assertRestrictionStays { entries = listOf(it) }
    }

    /** The same on an agent's page. */
    @Test fun aRestrictionStaysInSightWhileStoppingOnAnAgentsPageLargeRtl() {
        var entries by mutableStateOf(listOf(codex(), claude()))
        open({ entries }, onTarget = {}, fontScale = 2f, rtl = true)
        composeRule.onNodeWithTag(rowTag(CODEX)).performClick()
        composeRule.waitForIdle()
        assertRestrictionStays { entries = listOf(it, claude()) }
    }

    /** Shows Codex restricted, then stopping, then unanswered: both words stay in sight and Stop stays in place. */
    private fun assertRestrictionStays(show: (AgentSelectorEntry) -> Unit) {
        val stop = checkNotNull(codex().stop)
        val rule = context.getString(R.string.agent_prompt_nobody, "Codex")
        val before = onScreen(stopTag(CODEX))
        val statuses =
            listOf(
                stop to null,
                stop.copy(status = AgentRequestStatus.AwaitingAgent) to R.string.agent_turn_stopping,
                stop.copy(noResponse = true) to R.string.agent_request_unanswered,
            )
        for ((actions, status) in statuses) {
            show(codex().copy(stop = actions, promptHolders = emptyList()))
            composeRule.waitForIdle()
            val seen = seen(rule)
            assertTrue(seen, rule in seen)
            if (status != null) assertTrue(seen, seen.startsWith(context.getString(status)))
            assertEquals(seen, before, onScreen(stopTag(CODEX)))
        }
    }

    /** An agent that starts working while the list is open waits for the next opening, so it moves no other row. */
    @Test fun aJoiningAgentWaitsForTheNextOpening() {
        var entries by mutableStateOf(listOf(codex(), claude()))
        open({ entries }, onTarget = {})
        val places = { listOf(stopTag(CODEX), stopTag(CLAUDE), rowTag(CODEX), rowTag(CLAUDE)).map(::onScreen) }
        val before = places()
        entries = listOf(gemini(), codex(), claude())
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(rowTag(GEMINI)).assertDoesNotExist()
        assertEquals(before, places())

        repeat(2) {
            composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performSemanticsAction(SemanticsActions.OnClick)
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithTag(rowTag(GEMINI)).assertExists()
    }

    /** An agent that is blocked or leaves would let the rows above it slide down, so the menu closes. */
    @Test fun anAgentLeavingClosesTheMenu() {
        var entries by mutableStateOf(listOf(codex(), claude()))
        open({ entries }, onTarget = {})
        entries = listOf(codex())
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(AGENT_SELECTOR_MENU_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        composeRule.onNodeWithTag(stopTag(CODEX)).assertExists()
    }

    /** A setting waiting for the agent's answer keeps its row, disabled, so the answer moves no button. */
    @Test fun aSettingRequestMovesNothing() {
        val waiting = codex().copy(settings = codex().settings.map { it.copy(enabled = false, waits = true) })
        var entries by mutableStateOf(listOf(waiting))
        open({ entries }, onTarget = {})
        composeRule.onNodeWithText("Model").assertIsNotEnabled()
        val places = { listOf(stopTag(CODEX), AGENT_SELECTOR_TARGET_ROW_TAG).map(::onScreen) }
        val before = places()
        entries = listOf(codex())
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Model").assertIsEnabled()
        assertEquals(before, places())
    }

    /** With double font size the name, the model and its version stay whole beside the buttons of a row and a page. */
    @Test fun largeTextKeepsTheWholeModelName() = assertModelNamesWhole(rtl = false)

    /** The same, right to left. */
    @Test fun largeTextKeepsTheWholeModelNameRtl() = assertModelNamesWhole(rtl = true)

    /** Beside a Stop the short line is the model with its version, and TalkBack still says the agent is working. */
    @Test fun aWorkingRowKeepsItsModelAndVersion() {
        open(listOf(codex(), claude()))
        val working = context.getString(R.string.agent_turn_working)
        composeRule
            .onNodeWithText("Opus 4.6", useUnmergedTree = true)
            .assert(hasContentDescription("Opus 4.6, $working, claude-opus-4-6"))
    }

    /** A pending Stop is announced and cannot be pressed twice. */
    @Test fun aPendingStopIsAnnouncedAndDisabled() {
        open(listOf(codex(status = AgentRequestStatus.Sending)))
        composeRule
            .onNodeWithContentDescription(stopText("Codex"))
            .assertIsNotEnabled()
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    context.getString(R.string.agent_turn_stopping),
                ),
            )
    }

    private fun assertStepsMoveNothing(rtl: Boolean) {
        var entries by mutableStateOf(listOf(codex(), claude(), gemini()))
        open({ entries }, onTarget = {}, fontScale = 2f, rtl = rtl)
        val agents = listOf(CODEX, CLAUDE, GEMINI)
        val mentions = agents.map { "$AGENT_SELECTOR_AGENT_MENTION_TAG_PREFIX.$it" }
        val tags = agents.map(::rowTag) + mentions + listOf(stopTag(CODEX), stopTag(CLAUDE))
        val before = tags.associateWith(::onScreen)
        val stop = onScreen(stopTag(GEMINI))
        for ((step, entry) in steps(gemini())) {
            entries = listOf(codex(), claude(), entry)
            composeRule.waitForIdle()
            assertEquals(step, before, tags.associateWith(::onScreen))
            if (entry.stop != null) assertEquals(step, stop, onScreen(stopTag(GEMINI)))
        }
    }

    /** What [working] shows while its turn is stopped, tried again and ended, and what other states it can be in. */
    private fun steps(working: AgentSelectorEntry): List<Pair<String, AgentSelectorEntry>> {
        val stop = checkNotNull(working.stop)
        return listOf(
            // First straight from working, before a taller line could have made room already.
            "turn ended" to working.idle(),
            "working" to working,
            "stopping" to working.copy(stop = stop.copy(status = AgentRequestStatus.AwaitingAgent)),
            "no response" to working.copy(stop = stop.copy(noResponse = true)),
            "ready" to working.idle(),
            "waiting for the viewer" to working.copy(status = AgentStatus.WaitingForYou, stop = null),
            "waiting" to working.copy(status = AgentStatus.Waiting, stop = null),
            "working again" to working,
        )
    }

    private fun assertAStartingTurnMovesNothing(
        name: String,
        fontScale: Float = 1f,
        rtl: Boolean = false,
    ) {
        val targets = mutableListOf<String>()
        val agent = codex().copy(name = name)
        var entries by mutableStateOf(listOf(agent.idle(), claude().idle()))
        open({ entries }, onTarget = { targets += it.name }, fontScale = fontScale, rtl = rtl)
        val places = {
            listOf(mentionBounds(CODEX), rowBounds(CODEX), mentionBounds(CLAUDE), rowBounds(CLAUDE)) +
                bounds(AGENT_SELECTOR_MENU_TAG)
        }
        val before = places()

        entries = listOf(agent, claude().idle())
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription(stopText("Codex")).assertExists()
        assertEquals(before, places())

        composeRule
            .onNodeWithTag(AGENT_SELECTOR_MENU_TAG)
            .performTouchInput { click(before.first().center - before.last().topLeft) }
        composeRule.waitForIdle()
        assertEquals("the tap still mentions the agent", listOf(agent.name), targets)
        assertEquals("no Stop was sent", emptyList<Any>(), stopped)
    }

    private fun assertModelNamesWhole(rtl: Boolean) {
        open({ listOf(codex(), claude()) }, onTarget = {}, fontScale = 2f, rtl = rtl)
        assertWhole("GPT-5.1 Codex")
        assertWhole("Claude Code")
        assertWhole("Opus 4.6")
        composeRule.onNodeWithTag(rowTag(CODEX)).performClick()
        composeRule.waitForIdle()
        assertWhole("GPT-5.1 Codex")
    }

    /** No part of [text] is cut off or replaced by an ellipsis. */
    private fun assertWhole(text: String) {
        val layout = layoutOf(text)
        val shown = layout.getLineEnd(layout.lineCount - 1, visibleEnd = true)
        assertEquals("$text is cut off", text.length, shown)
        assertFalse("$text is cut off", layout.didOverflowHeight)
    }

    /** The part of the line with [words] that is not cut off. */
    private fun seen(words: String): String {
        val layout = layoutOf(words, substring = true)
        val end = layout.getLineEnd(layout.lineCount - 1, visibleEnd = true)
        return layout.layoutInput.text.text
            .take(end)
    }

    private fun layoutOf(
        text: String,
        substring: Boolean = false,
    ): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText(text, substring = substring, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    private fun stopText(name: String) = context.getString(R.string.agent_turn_stop_description, name)

    private fun rowTag(hex: String) = "$AGENT_SELECTOR_AGENT_OPEN_TAG_PREFIX.$hex"

    /** Where the row that opens an agent's page sits. */
    private fun rowBounds(hex: String): Rect = bounds(rowTag(hex))

    private fun mentionBounds(hex: String): Rect = bounds("$AGENT_SELECTOR_AGENT_MENTION_TAG_PREFIX.$hex")

    private fun stopTag(hex: String) = "$AGENT_MENU_STOP_TAG_PREFIX.$hex"

    /** Where [tag] is on the screen: its place in the menu's window, and where that window is now. */
    private fun onScreen(tag: String): Rect {
        val node = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        val window = (node.root as ViewRootForTest).view.rootView.layoutParams as WindowManager.LayoutParams
        return node.boundsInRoot.translate(window.x.toFloat(), window.y.toFloat())
    }

    private fun bounds(tag: String): Rect = composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun open(
        entries: List<AgentSelectorEntry>,
        expand: Boolean = true,
    ) = open({ entries }, expand)

    /** The composer's agent button over [entries], with its menu open when [expand] is on. */
    private fun open(
        entries: () -> List<AgentSelectorEntry>,
        expand: Boolean = true,
        onTarget: ((AgentSelectorEntry) -> Unit)? = null,
        fontScale: Float = 1f,
        rtl: Boolean = false,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = false, fontScale = fontScale, rtl = rtl) {
                Surface {
                    Box(Modifier.padding(top = 600.dp, start = 16.dp)) {
                        AgentComposerSelector(
                            entries = entries(),
                            onSet = { _, _, _ -> },
                            onDetails = {},
                            onTarget = onTarget,
                        )
                    }
                }
            }
        }
        if (expand) composeRule.onNodeWithTag(AGENT_SELECTOR_BUTTON_TAG).performClick()
        composeRule.waitForIdle()
    }

    /** Opens the menu with [entries] and records its popup. */
    private fun record(
        name: String,
        entries: List<AgentSelectorEntry>,
        amoled: Boolean = false,
        rtlLarge: Boolean = false,
    ) {
        composeRule.setContent {
            ShotsTheme(
                darkTheme = amoled,
                amoled = amoled,
                fontScale = if (rtlLarge) 2f else 1f,
                rtl = rtlLarge,
            ) {
                Surface { Menu(entries) }
            }
        }
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    @Composable
    private fun Menu(entries: List<AgentSelectorEntry>) {
        Box(Modifier.padding(16.dp).testTag(TAG)) {
            AgentSelectorMenuContent(
                entries,
                onSetting = { _, _ -> },
                onDetails = {},
                onPickTarget = if (entries.size > 1) ({}) else null,
            )
        }
    }

    private fun codex(
        status: AgentRequestStatus = AgentRequestStatus.Idle,
        noResponse: Boolean = false,
    ) = working(CODEX, "Codex", AgentLab.OpenAi, "gpt-5.1-codex", status, noResponse)

    private fun claude(
        status: AgentRequestStatus = AgentRequestStatus.Idle,
        noResponse: Boolean = false,
    ) = working(CLAUDE, "Claude Code", AgentLab.Anthropic, "claude-opus-4-6", status, noResponse)

    private fun gemini(): AgentSelectorEntry {
        val idle = AgentRequestStatus.Idle
        return working(GEMINI, "Gemini", AgentLab.Google, "gemini-3-pro", idle, noResponse = false)
    }

    private fun working(
        hex: String,
        name: String,
        lab: AgentLab,
        model: String,
        status: AgentRequestStatus,
        noResponse: Boolean,
    ) = AgentSelectorEntry(
        pubkeyHex = hex,
        name = name,
        pictureUrl = null,
        status = AgentStatus.Working,
        session = "session",
        lab = lab,
        settings = listOf(AgentSelectorSetting(AgentSessionSetting("model", "Model", model, listOf(model)), true)),
        stop =
            AgentItemActions(
                agentName = name,
                enabled = true,
                status = status,
                noResponse = noResponse,
                onSend = { stopped += name to it },
            ),
    )

    private fun AgentSelectorEntry.idle() = copy(status = AgentStatus.Idle, stop = null)

    private val ready =
        codex().copy(pubkeyHex = "c3".repeat(32), name = "Reviewer", status = AgentStatus.Idle, stop = null)

    private companion object {
        const val TAG = "agent-menu-stop"
        val CODEX = "a1".repeat(32)
        val CLAUDE = "b2".repeat(32)
        val GEMINI = "d4".repeat(32)
    }
}
