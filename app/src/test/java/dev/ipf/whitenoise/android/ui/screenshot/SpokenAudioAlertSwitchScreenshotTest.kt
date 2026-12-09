package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.notifications.SpokenAudioAlertPreferences
import dev.ipf.whitenoise.android.ui.settings.SpokenAudioAlertControl
import dev.ipf.whitenoise.android.ui.settings.SpokenAudioAlertSwitch
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The "Quiet during podcasts" switch row and its stored value (#1717). */
@Config(qualifiers = "w360dp-h640dp-mdpi")
class SpokenAudioAlertSwitchScreenshotTest : ShotsComposeTest() {
    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    /** Starts from the default choice. */
    @Before fun setUp() = clearChoice()

    /** Leaves the shared preference file as other tests expect it. */
    @After fun tearDown() = clearChoice()

    @Test fun light() = capture("light")

    /** On, right to left with doubled text. */
    @Test fun rtlLargeText() = capture("rtl_large", dark = true, rtl = true, large = true)

    /** The control starts off and a tap stores the new value. */
    @Test fun theSwitchStartsOffAndATapIsStored() {
        composeRule.setContent { WhiteNoiseTheme { Column { SpokenAudioAlertControl() } } }
        val row = composeRule.onNodeWithTag("notification-quiet-spoken-audio")
        row.assertIsOff()
        row.performClick()
        row.assertIsOn()
        assertTrue(SpokenAudioAlertPreferences.enabled(context))
    }

    private fun capture(
        name: String,
        dark: Boolean = false,
        rtl: Boolean = false,
        large: Boolean = false,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark, amoled = false) {
                CompositionLocalProvider(
                    LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                    LocalDensity provides Density(LocalDensity.current.density, if (large) 2f else 1f),
                ) {
                    Surface(modifier = Modifier.width(360.dp).testTag("spoken-audio-switch")) {
                        Column { SpokenAudioAlertSwitch(checked = true, onCheckedChange = {}) }
                    }
                }
            }
        }
        composeRule
            .onNodeWithTag("spoken-audio-switch")
            .captureRoboImage("src/test/snapshots/notification_quiet_spoken_audio_$name.png")
    }

    private fun clearChoice() {
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .remove(SpokenAudioAlertPreferences.KEY)
            .commit()
    }
}
