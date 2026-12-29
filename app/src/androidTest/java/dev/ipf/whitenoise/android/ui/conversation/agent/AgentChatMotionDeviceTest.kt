package dev.ipf.whitenoise.android.ui.conversation.agent

import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.Surface
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.applyPreComposeWindowBackground
import dev.ipf.whitenoise.android.state.AppThemeMode
import dev.ipf.whitenoise.android.ui.conversation.traceMotionFrames
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val TIMEOUT_MS = 5_000L
private const val HOLD_MS = 600L

/** Records the production agent controls with physical input and unmodified Android animation clocks. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class AgentChatMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val groupButton = By.desc(context.getString(R.string.agent_selector_description_several, 2))
    private val singleButton = By.desc(context.getString(R.string.agent_selector_description_ready, "Atlas"))
    private val details = By.text(context.getString(R.string.agent_selector_details))
    private val back = By.desc(context.getString(R.string.back))
    private val model = By.textContains("Model")
    private val deep = By.text("Deep")
    private val atlasOpen = By.textContains("Atlas")

    /** Drill in and out through both headers, then revoke the setting synchronously on selection. */
    @Test
    fun reverseAgentAndOptionPagesThenChooseModel() =
        record("agent_pages") { fixture, mark ->
            tap(groupButton, "open", mark)
            tap(atlasOpen, "agent", mark)
            tap(model, "options", mark)
            node(deep)
            tap(back, "back_to_agent", mark)
            gone(deep)
            node(model)
            tap(back, "back_to_agents", mark)
            node(By.textContains("River"))
            tap(atlasOpen, "agent_again", mark)
            tap(model, "options_again", mark)
            tap(deep, "choose", mark)
            gone(deep)
            scenario.scenario.onActivity { assertEquals(listOf("Atlas/model/Deep"), fixture.choices) }
            tap(groupButton, "reopen", mark)
            node(By.textContains("River"))
            node(By.textContains("Deep"))
            mark("system_back")
            device.pressBack()
            gone(details)
        }

    /** Measure settled rows once. The probes between page taps must not wait for accessibility to idle. */
    @Test
    fun interruptSelectorPagesAndCancelWithoutChoosing() =
        record("agent_cancel", group = false) { fixture, mark ->
            tap(singleButton, "open", mark)
            tap(model, "measure_options", mark)
            val option = node(deep).visibleBounds
            val header = node(By.textContains("Atlas · Model")).visibleBounds
            // A text-only node can be narrower than the row. Aim inside both the settled and sliding row.
            if (option.width() < 96 * context.resources.displayMetrics.density) {
                option.offset((64 * context.resources.displayMetrics.density).toInt(), 0)
            }
            mark("cancel_press")
            touch(option, cancel = true)
            settle()
            node(deep)
            tap(back, "return", mark)
            val row = node(model).visibleBounds
            mark("enter")
            touch(row)
            SystemClock.sleep(40L)
            mark("early_option")
            touch(option)
            settle()
            node(deep)
            tap(back, "return_again", mark)
            mark("enter_again")
            touch(row)
            SystemClock.sleep(205L)
            mark("reverse")
            touch(header)
            settle()
            node(details)
            gone(deep)
            mark("new_options")
            touch(row)
            SystemClock.sleep(90L)
            mark("replace_session")
            scenario.scenario.onActivity { fixture.replaceSession() }
            settle()
            node(details)
            gone(deep)
            tap(model, "options_after_refresh", mark)
            node(deep)
            mark("back_cancel")
            device.pressBack()
            gone(deep)
            tap(singleButton, "reopen", mark)
            node(details)
            mark("outside_cancel")
            assertTrue(device.click(device.displayWidth / 2, device.displayHeight / 4))
            gone(details)
            scenario.scenario.onActivity { assertTrue(fixture.choices.isEmpty()) }
        }

    /** Stop in the menu disables itself while pending. Inspect the breathing mark through the hold and fade. */
    @Test
    fun stopWorkingTurnAndReturnToReady() =
        record("agent_stop", group = false) { fixture, mark ->
            val working = By.desc(context.getString(R.string.agent_selector_description_working, "Atlas"))
            val stop = By.desc(context.getString(R.string.agent_turn_stop_description, "Atlas"))
            mark("start")
            scenario.scenario.onActivity { fixture.startTurn() }
            node(working)
            SystemClock.sleep(2_250L)
            gone(stop)
            tap(working, "open", mark)
            val stopBounds = node(stop).visibleBounds
            tap(stop, "stop", mark)
            assertFalse(node(stop).isEnabled)
            node(By.textContains(context.getString(R.string.agent_turn_stopping)))
            mark("repeat_at_stop")
            touch(stopBounds)
            settle()
            mark("confirm")
            scenario.scenario.onActivity {
                assertEquals(1, fixture.interrupts)
                fixture.confirmCancellation()
            }
            gone(stop)
            node(By.text(context.getString(R.string.agent_turn_stopped)))
            mark("touch_where_stop_was")
            touch(stopBounds)
            settle()
            node(details)
            device.pressBack()
            gone(details)
            node(singleButton)
            SystemClock.sleep(2_100L)
        }

    /** Inspect disclosure growth, a live output replacement, collapse and the failed-turn variant. */
    @Test
    fun expandActivityUpdateOutputAndDiscloseFailure() =
        record("agent_activity", group = false) { fixture, mark ->
            val tool = By.textContains(TOOL_LINE)
            val failed = By.textContains(context.getString(R.string.agent_turn_failed))
            mark("begin_read")
            scenario.scenario.onActivity { fixture.beginRead() }
            settle()
            val initialY = node(tool).visibleBounds.centerY()
            tap(tool, "expand", mark)
            node(By.textContains(FIRST_LINE))
            val expandedY = node(tool).visibleBounds.centerY()
            assertTrue("The expanded output makes room above the composer", expandedY < initialY)
            mark("grow")
            scenario.scenario.onActivity { fixture.finishRead() }
            node(By.textContains(LAST_LINE))
            settle()
            assertTrue("Extra lines must increase the open row height", node(tool).visibleBounds.centerY() < expandedY)
            tap(tool, "collapse", mark)
            gone(By.textContains(LAST_LINE))
            assertEquals(initialY, node(tool).visibleBounds.centerY())
            tap(failed, "open_failure", mark)
            val copy = By.text(context.getString(R.string.agent_copy_details))
            node(copy)
            tap(failed, "close_failure", mark)
            gone(copy)
        }

    /** The second chip starts partially clipped on the portrait Pixel. Follow both reveals and return from Activity. */
    @Test
    fun revealClippedOverviewChipsAndReturnFromActivity() =
        record("agent_overview") { _, mark ->
            tap(groupButton, "open", mark)
            tap(details, "agent_details", mark)
            node(By.text("North route"))
            revealChip(RIVER_CHIP, "South route", "select_river", mark)
            revealChip(ATLAS_CHIP, "North route", "select_atlas", mark)
            tap(model, "show_choices", mark)
            node(deep)
            tap(model, "hide_choices", mark)
            gone(deep)
            tap(By.text(context.getString(R.string.agent_overview_activity)), "activity", mark)
            node(By.text(context.getString(R.string.agent_activity)))
            tap(back, "back_to_overview", mark)
            node(By.text("North route"))
            mark("dismiss")
            device.pressBack()
            gone(By.text("North route"))
            node(groupButton)
        }

    /** Switch between agents in the first menu and check the composer anchor follows the mention selection. */
    @Test
    fun switchAndClearMentionInTheFirstMenu() =
        record("agent_target") { fixture, mark ->
            val initial = node(groupButton).visibleBounds
            val atlasMention =
                By.desc(context.getString(R.string.agent_selector_mention_agent, "Atlas")).checkable(true)
            val riverMention =
                By.desc(context.getString(R.string.agent_selector_mention_agent, "River")).checkable(true)
            tap(groupButton, "open", mark)
            assertFalse(node(atlasMention).isChecked)
            assertFalse(node(riverMention).isChecked)
            tap(atlasMention, "target_first", mark)
            scenario.scenario.onActivity { assertEquals(listOf("Atlas"), fixture.targets) }
            assertTrue(node(atlasMention).isChecked)
            tap(riverMention, "switch_to_second", mark)
            assertTrue(node(riverMention).isChecked)
            assertFalse(node(atlasMention).isChecked)
            mark("dismiss_targeted")
            device.pressBack()
            gone(details)
            val ready = context.getString(R.string.agent_selector_description_ready, "River")
            val targeted = By.desc(context.getString(R.string.agent_selector_description_with_target, ready, "River"))
            assertEquals(initial, node(targeted).visibleBounds)
            tap(targeted, "targeted_menu", mark)
            assertTrue(node(riverMention).isChecked)
            tap(riverMention, "clear", mark)
            assertFalse(node(riverMention).isChecked)
            mark("dismiss_cleared")
            device.pressBack()
            gone(details)
            assertEquals(initial, node(groupButton).visibleBounds)
            scenario.scenario.onActivity { assertEquals(listOf("Atlas", "River", "River"), fixture.targets) }
        }

    /** The selected chip must scroll farther into view as the detail title changes. */
    private fun revealChip(
        label: String,
        expectedTitle: String,
        action: String,
        mark: (String) -> Unit,
    ) {
        val selector = By.desc(label)
        val before = node(selector).visibleBounds
        tap(selector, action, mark)
        node(By.text(expectedTitle))
        val after = node(selector).visibleBounds
        assertTrue("The clipped chip must move into view. $before became $after", after.width() > before.width())
    }

    /** Look up the node again after every page change so a stale popup cannot supply its bounds. */
    private fun node(selector: BySelector): UiObject2 {
        val result = device.wait(Until.findObject(selector), TIMEOUT_MS)
        return checkNotNull(result) { "Missing $selector" }
    }

    /** Allow the exit to finish after the accessibility node disappears. */
    private fun gone(selector: BySelector) {
        assertTrue("Still visible $selector", device.wait(Until.gone(selector), TIMEOUT_MS))
        settle()
    }

    /** Leave a stable endpoint in the recording before the next gesture. */
    private fun settle() = SystemClock.sleep(HOLD_MS)

    /** Mark the gesture beside the input event so lookup time stays outside the transition. */
    private fun tap(
        selector: BySelector,
        action: String,
        mark: (String) -> Unit,
    ) {
        val bounds = node(selector).visibleBounds
        mark(action)
        touch(bounds)
        settle()
    }

    /** Send touchscreen input directly, without a UI-automation idle interval before the next gesture. */
    private fun touch(
        bounds: Rect,
        cancel: Boolean = false,
    ) {
        val down = SystemClock.uptimeMillis()
        val x = bounds.exactCenterX()
        val y = bounds.exactCenterY()
        val end = if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP
        for (action in listOf(MotionEvent.ACTION_DOWN, end)) {
            if (action == MotionEvent.ACTION_CANCEL) SystemClock.sleep(120L)
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                check(instrumentation.uiAutomation.injectInputEvent(event, true)) { "Touch rejected at $bounds" }
            } finally {
                event.recycle()
            }
        }
    }

    /** Drive the selected conversation fixture while collecting activity frame timings. */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun record(
        name: String,
        group: Boolean = true,
        exercise: (AgentChatMotionFixture, (String) -> Unit) -> Unit,
    ) {
        val fixture = AgentChatMotionFixture(context, group)
        scenario.scenario.traceMotionFrames(name) { mark ->
            mark("mount")
            scenario.scenario.onActivity { activity ->
                activity.enableEdgeToEdge()
                activity.window.applyPreComposeWindowBackground(AppThemeMode.Amoled, systemDarkTheme = true)
                activity.setContent {
                    WhiteNoiseTheme(darkTheme = true, amoled = true) {
                        Surface(Modifier.semantics { testTagsAsResourceId = true }) { fixture.Chat() }
                    }
                }
            }
            node(if (group) groupButton else singleButton)
            settle()
            exercise(fixture, mark)
            settle()
        }
    }
}
