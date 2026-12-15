package dev.ipf.whitenoise.android.ui.conversation

import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.maestro.MaestroMotionPresentation
import dev.ipf.whitenoise.android.maestro.MaestroPresentationFixture
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Records repeated production flights at measured, fixed endpoints without posting to a chat. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class MessageFlightMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    /** Exercises repeated sends from the lower text sample to the upper one. */
    @Test
    fun measuredSendFlights() = record("send")

    /** Exercises repeated thumbs-up reactions from the measured glyph to the reaction chip. */
    @Test
    fun measuredReactionFlights() = record("reaction")

    /** Runs the selected motion for three seconds and verifies the start and dismissal events. */
    private fun record(kind: String) {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val expected = listOf("motion-started", "dismiss")
        val fixture = MaestroPresentationFixture("surface-motion-$kind", expected, "ab".repeat(32))
        try {
            scenario.scenario.onActivity { activity ->
                activity.setContent {
                    WhiteNoiseTheme(darkTheme = true, amoled = true) {
                        Surface(Modifier.fillMaxSize()) { MaestroMotionPresentation(fixture) }
                    }
                }
            }
            val start = By.text("Start $kind motion")
            checkNotNull(device.wait(Until.findObject(start), 10_000L)).click()
            SystemClock.sleep(3_000L)
            checkNotNull(device.wait(Until.findObject(By.text("Dismiss motion")), 5_000L)).click()
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.scenario.onActivity { fixture.verify() }
        } finally {
            scenario.scenario.onActivity { it.setContent {} }
            fixture.close()
        }
    }
}
