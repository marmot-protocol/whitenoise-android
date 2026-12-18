package dev.ipf.whitenoise.android.ui.conversation.messages

import android.os.SystemClock
import android.view.inspector.WindowInspector
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.traceMotionFrames
import dev.ipf.whitenoise.android.ui.settings.SettingsRecording
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Records the production report sheet with a real keyboard and a local send failure. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ReportFailureMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    private var team by mutableStateOf(true)
    private var form by mutableStateOf(ReportFormState())
    private val submissions = mutableListOf<String>()

    /** Toggle the team copy, fill the explanation, and let the sheet itself scroll the failure into view. */
    @Test
    fun teamToggleAndFailureWhileTyping() {
        val scene =
            SettingsRecording(scenario) {
                ReportMessageSheet(
                    onDismissRequest = { error("Unexpected dismissal") },
                    onSubmit = { _, text, _ ->
                        submissions += text
                        form = ReportFormState(error = R.string.report_team_failed)
                    },
                    audience = ReportAudience.GroupAndTeam,
                    sendToTeam = team,
                    onSendToTeamChange = { team = it },
                    form = form,
                )
            }
        val send = scene.text(R.string.report_message_send)
        val toggle = scene.text(R.string.report_team_send_toggle)
        val field = By.clazz("android.widget.EditText")
        val failure = scene.text(R.string.report_team_failed)
        scene.hold(send)
        scenario.scenario.traceMotionFrames("report_failure") { mark ->
            mark("scroll_body")
            revealLowerForm(scene)
            scene.hold(toggle)
            for (enabled in listOf(false, true)) {
                mark(if (enabled) "team_on" else "team_off")
                scene.tap(toggle)
                scene.hold(toggle)
                scenario.scenario.onActivity { assertEquals(enabled, team) }
            }
            mark("keyboard")
            scene.tap(field)
            val focused = By.clazz("android.widget.EditText").focused(true)
            scene.hold(focused)
            val evidence = "The sender used another name.\nThe same message arrived again."
            mark("explanation")
            scene.find(focused).text = evidence
            scene.hold(focused)
            val before = scene.find(send).visibleBounds
            assertTrue(before.bottom <= keyboardTop())
            mark("submit")
            scene.tap(send)
            scene.hold(failure)
            val error = scene.find(failure).visibleBounds
            val after = scene.find(send).visibleBounds
            assertTrue("Error must be visible above Send", !error.isEmpty && error.bottom <= after.top)
            assertTrue("Send must stay above the keyboard", after.bottom <= keyboardTop())
            assertEquals("Send moved during error reveal", before.centerY(), after.centerY())
            scenario.scenario.onActivity { assertEquals(listOf(evidence), submissions) }
        }
    }

    /** Swipe inside the body, above the pinned footer, before opening the keyboard. */
    private fun revealLowerForm(scene: SettingsRecording) {
        val device = scene.device
        val send = scene.find(scene.text(R.string.report_message_send)).visibleBounds
        val x = device.displayWidth / 3
        val start = send.top - device.displayHeight / 10
        assertTrue(device.swipe(x, start, x, start - device.displayHeight / 3, 40))
        SystemClock.sleep(650L)
    }

    /** Compare accessibility screen bounds with the focused dialog's actual docked keyboard edge. */
    private fun keyboardTop(): Int {
        var top = 0
        scenario.scenario.onActivity {
            val root = WindowInspector.getGlobalWindowViews().first { it.hasWindowFocus() }
            val insets = checkNotNull(ViewCompat.getRootWindowInsets(root))
            val ime = WindowInsetsCompat.Type.ime()
            val height = insets.getInsets(ime).bottom
            assertTrue("A docked keyboard must remain open", insets.isVisible(ime) && height > 0)
            val origin = IntArray(2)
            root.getLocationOnScreen(origin)
            top = origin[1] + root.height - height
        }
        return top
    }
}
