package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.LinkedDeviceRoster
import dev.ipf.whitenoise.android.state.LinkedDeviceRosterState
import dev.ipf.whitenoise.android.ui.devices.LinkedDevicesContent
import dev.ipf.whitenoise.android.ui.devices.fixtureRosterState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/** The linked-device roster in each read state. */
@Config(qualifiers = "en-rUS-w360dp-h900dp-mdpi")
class LinkedDevicesScreenshotTest : ShotsComposeTest() {
    @get:Rule val clock = ShotsClockRule()

    /** This device, two siblings and a pending removal in the light theme. */
    @Test fun rosterLight() = capture("linked_devices_roster_light", fixtureRosterState())

    /** This device, two siblings and a pending removal on pure-black AMOLED. */
    @Test fun rosterAmoled() = capture("linked_devices_roster_amoled", fixtureRosterState(), dark = true, amoled = true)

    /** The roster wraps without clipping in RTL at double font scale. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h1600dp-mdpi")
    fun rosterRtlLargeFont() = capture("linked_devices_roster_rtl_large_font", fixtureRosterState(), rtl = true)

    /** A failed refresh keeps the rows under the failure notice and Retry. */
    @Test fun refreshFailedKeepsRows() {
        capture("linked_devices_refresh_failed_light", fixtureRosterState().copy(readFailed = true))
    }

    @Test fun firstReadFailed() {
        capture("linked_devices_first_read_failed_dark", LinkedDeviceRosterState(readFailed = true), dark = true)
    }

    @Test fun loading() = capture("linked_devices_loading_light", LinkedDeviceRosterState(refreshing = true))

    @Test fun empty() =
        capture(
            "linked_devices_empty_light",
            LinkedDeviceRosterState(roster = LinkedDeviceRoster(null, emptyList(), emptyList())),
        )

    private fun capture(
        name: String,
        state: LinkedDeviceRosterState,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
    ) {
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, if (rtl) 2f else density.fontScale),
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = dark, amoled = amoled) {
                    LinkedDevicesContent(state, onBack = {})
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
