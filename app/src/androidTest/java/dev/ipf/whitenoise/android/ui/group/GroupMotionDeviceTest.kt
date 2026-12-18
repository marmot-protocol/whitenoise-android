@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import android.os.SystemClock
import android.view.KeyEvent
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.traceMotionFrames
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsRecording
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDateTime
import java.time.ZoneOffset

/** The real group timer, default timer and mute pickers with in-memory callback receipts only. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class GroupMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    /** Collapse the inline warning, confirm a different pick, repeat it, then turn the timer off directly. */
    @Test
    fun timerWarningCancelsAndOnlyConfirmedChangesApply() {
        val timer = TimerFixture(86_400L)
        val scene = SettingsRecording(scenario) { timer.Content() }
        scene.record(scenario, "group_presets") {
            openTimer()
            tap("warn_hour", text(R.string.disappearing_1_hour))
            tap("cancel", text(R.string.cancel))
            scene.absent(text(R.string.disappearing_confirm_button))
            tap("warn_minutes", text(R.string.disappearing_5_minutes))
            tap("confirm", text(R.string.disappearing_confirm_button))
            timer.checkClosed(scene, scenario, 300L)
            openTimer()
            tap("same", text(R.string.disappearing_5_minutes))
            timer.checkClosed(scene, scenario, 300L)
            openTimer()
            tap("off", text(R.string.disappearing_off))
            timer.checkClosed(scene, scenario, 300L, 0L)
        }
    }

    /** Exercise both directions of the rolling readout, drag, clamp, discard and apply a fresh custom value. */
    @Test
    fun customTimerReversesScrubsAndDiscardsDraftOnBack() {
        val timer = TimerFixture(300L)
        val scene = SettingsRecording(scenario, amoled = false) { timer.Content() }
        scene.record(scenario, "group_custom") {
            openTimer()
            tap("custom", text(R.string.disappearing_custom))
            val up = desc(R.string.disappearing_custom_increase)
            val down = desc(R.string.disappearing_custom_decrease)
            scene.hold(up)
            val plus = scene.find(up).visibleCenter
            val minus = scene.find(down).visibleCenter
            mark("step_up")
            check(scene.device.click(plus.x, plus.y))
            SystemClock.sleep(80L)
            mark("reverse_step")
            check(scene.device.click(minus.x, minus.y))
            scene.hold(text(R.string.disappearing_5_minutes))
            val span = plus.x - minus.x
            mark("scrub")
            check(scene.device.swipe(minus.x + span / 4, minus.y, plus.x - span / 4, plus.y, 65))
            scene.absent(text(R.string.disappearing_5_minutes))
            tap("clamp_weeks", text(R.string.disappearing_unit_weeks))
            scene.hold(text(R.string.disappearing_4_weeks))
            tap("header_back", desc(R.string.back))
            tap("custom_again", text(R.string.disappearing_custom))
            scene.hold(text(R.string.disappearing_5_minutes))
            tap("unit_hours", text(R.string.disappearing_unit_hours))
            tap("step_hour", up)
            tap("set", text(R.string.disappearing_set))
            timer.checkClosed(scene, scenario, 21_600L)
            openTimer()
            tap("lengthen", text(R.string.disappearing_8_hours))
            timer.checkClosed(scene, scenario, 21_600L, 28_800L)
            reverseCustom(scene, timer)
        }
    }

    /** System Back partway into Custom must return to the preset grid before Back dismisses the sheet. */
    private fun GroupActions.reverseCustom(
        scene: SettingsRecording,
        timer: TimerFixture,
    ) {
        openTimer()
        val custom = text(R.string.disappearing_custom)
        tap("shorter_custom", custom)
        tap("unit_minutes", text(R.string.disappearing_unit_minutes))
        tap("warn_on_return", text(R.string.disappearing_set))
        scene.hold(text(R.string.disappearing_confirm_button))
        tap("keep_hours", text(R.string.cancel))
        scene.absent(text(R.string.disappearing_confirm_button))
        scene.hold(custom)
        val entry = scene.find(custom).visibleCenter
        mark("enter")
        check(scene.device.click(entry.x, entry.y))
        SystemClock.sleep(90L)
        back("reverse")
        scene.hold(text(R.string.disappearing_off))
        scene.absent(text(R.string.disappearing_set))
        tap("enter_again", custom)
        scene.hold(text(R.string.disappearing_set))
        back("settled_back")
        scene.hold(text(R.string.disappearing_off))
        back("dismiss")
        timer.checkClosed(scene, scenario, 21_600L, 28_800L)
    }

    /** The Settings dialog has its own Back handling and replaces the list inside a single dialog. */
    @Test
    fun defaultTimerBackRestoresRowsBeforeCustomSet() {
        val timer = TimerFixture(300L)
        val scene = SettingsRecording(scenario) { timer.Content(defaultTimer = true) }
        scene.record(scenario, "default_timer") {
            tap("open", By.res(LAUNCHER))
            openDefaultCustom("custom")
            tap("change", desc(R.string.disappearing_custom_increase))
            scene.absent(text(R.string.disappearing_5_minutes))
            back("discard")
            openDefaultCustom("reopen")
            scene.hold(text(R.string.disappearing_5_minutes))
            tap("unit", text(R.string.disappearing_unit_days))
            tap("set", text(R.string.disappearing_set))
            timer.checkClosed(scene, scenario, 432_000L)
        }
    }

    /** Cancel the calendar, return from the clock, then commit a fixed future time followed by a preset. */
    @Test
    fun muteCalendarAndClockReturnToChoicesWithoutApplying() {
        val selected = mutableListOf<MuteTarget>()
        var open by mutableStateOf(false)
        val instant = LocalDateTime.of(2027, 1, 16, 12, 0)
        val expiry = instant.toInstant(ZoneOffset.UTC).toEpochMilli()
        val scene =
            SettingsRecording(scenario) {
                LaunchRow(R.string.mute_for) { open = true }
                if (open) {
                    MuteDurationDialog(
                        onDismiss = { open = false },
                        onSelect = {
                            selected.add(it)
                            open = false
                        },
                        nowMillis = { expiry - 3_600_000L },
                        zoneId = { ZoneOffset.UTC },
                        initialCustomDateTime = instant,
                    )
                }
            }
        scene.record(scenario, "group_mute") {
            tap("open", By.res(LAUNCHER))
            val custom = text(R.string.mute_duration_custom)
            tap("calendar", custom)
            scene.hold(text(R.string.next))
            tap("cancel_date", text(R.string.cancel))
            tap("calendar_again", custom)
            tap("clock", text(R.string.next))
            scene.hold(text(R.string.mute_custom_time_title))
            back("cancel_clock")
            tap("calendar_final", custom)
            tap("clock_final", text(R.string.next))
            tap("apply", text(R.string.mute))
            scene.absent(text(R.string.mute_custom_time_title))
            tap("reopen", By.res(LAUNCHER))
            tap("preset", text(R.string.mute_duration_8_hours))
            scene.absent(custom)
            scene.hold(By.res(LAUNCHER))
            scenario.scenario.onActivity {
                assertEquals(listOf(MuteTarget.At(expiry), MuteTarget.After(28_800_000L)), selected)
            }
        }
    }
}

private const val LAUNCHER = "group.motion.launch"

/** Give the picker a fixed launch target outside the sheet window. */
@Composable
private fun LaunchRow(
    @StringRes label: Int,
    onOpen: () -> Unit,
) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        SettingsGroup {
            row("picker") { context ->
                SettingsLink(
                    context = context,
                    title = stringResource(label),
                    onClick = onOpen,
                    modifier = Modifier.testTag(LAUNCHER),
                    leading = { SettingsLeadingIcon(R.drawable.ic_timer) },
                )
            }
        }
    }
}

private class TimerFixture(
    initialSecs: Long,
) {
    private var current by mutableLongStateOf(initialSecs)
    private var open by mutableStateOf(false)
    private val applied = mutableListOf<Long>()

    /** Record each write so dismissal and duplicate confirmation are observable. */
    private fun apply(secs: Long) {
        applied.add(secs)
        current = secs
    }

    /** Expose only the active picker’s duration to accessibility queries. */
    @Composable
    fun Content(defaultTimer: Boolean = false) {
        val label = if (defaultTimer) R.string.default_disappearing_messages else R.string.disappearing_messages
        // Keep duration text exclusive to the active picker for cross-window accessibility lookups.
        LaunchRow(label) { open = true }
        if (defaultTimer) {
            if (open) {
                DefaultDisappearingTimerDialog(
                    currentSecs = current,
                    explainer = stringResource(R.string.default_disappearing_messages_picker_detail),
                    onDismiss = { open = false },
                    onPick = ::apply,
                )
            }
        } else {
            DisappearingTimerEditor(
                open = open,
                currentSecs = current.toULong(),
                editable = true,
                identity = null,
                resetKeys = emptyArray(),
                onDismiss = { open = false },
                onApply = ::apply,
            )
        }
    }

    /** Check the writes after the sheet has left the screen. */
    fun checkClosed(
        scene: SettingsRecording,
        scenario: ActivityScenarioRule<BackOptInFixtureActivity>,
        vararg expected: Long,
    ) {
        scene.absent(scene.text(R.string.disappearing_set))
        scene.absent(scene.text(R.string.disappearing_custom))
        scene.hold(By.res(LAUNCHER))
        scenario.scenario.onActivity {
            check(!open)
            assertEquals(expected.toList(), applied)
        }
    }
}

/** Resolve selectors before marking input so accessibility waits are outside the measured transition. */
internal class GroupActions(
    private val scene: SettingsRecording,
    val mark: (String) -> Unit,
) {
    /** Match the translated picker label in the target application. */
    fun text(
        @StringRes id: Int,
    ): BySelector = scene.text(id)

    /** Use the localized accessibility label for icon actions. */
    fun desc(
        @StringRes id: Int,
    ): BySelector = By.desc(scene.string(id))

    /** Mark input after the launching control has settled. */
    fun tap(
        action: String,
        selector: BySelector,
    ) {
        scene.hold(selector)
        val point = scene.find(selector).visibleCenter
        mark(action)
        check(scene.device.click(point.x, point.y))
    }

    /** Send system Back so nested pickers exercise their own dismissal handlers. */
    fun back(action: String) {
        mark(action)
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    }

    /** Start the recording interval on the tap that launches the timer sheet. */
    fun openTimer() = tap("open", By.res(LAUNCHER))

    /** Bring the custom option into view on short screens before opening it. */
    fun openDefaultCustom(action: String) {
        val off = text(R.string.disappearing_off)
        val custom = text(R.string.disappearing_custom)
        scene.hold(text(R.string.cancel))
        if (!scene.device.hasObject(custom)) {
            val first = scene.find(off).visibleCenter
            val lower = scene.find(text(R.string.disappearing_1_day)).visibleCenter
            mark("scroll_rows")
            check(scene.device.swipe(lower.x, lower.y, first.x, first.y, 30))
        }
        tap(action, custom)
        scene.hold(text(R.string.disappearing_set))
    }
}

/** Pair group gestures with frame and action timestamps from the hosting activity. */
internal fun SettingsRecording.record(
    scenario: ActivityScenarioRule<BackOptInFixtureActivity>,
    name: String,
    exercise: GroupActions.() -> Unit,
) {
    scenario.scenario.traceMotionFrames(name) { mark -> GroupActions(this, mark).exercise() }
}
