package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.DeviceLinkAttemptFfi
import dev.ipf.marmotkit.DeviceLinkAttemptStateFfi
import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.deviceLinkActivityView
import dev.ipf.whitenoise.android.ui.devices.linkedDevicesActivity
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/** Focused production activity rows retain settings chrome, theme contrast and accessible text wrapping. */
@Config(qualifiers = "en-rUS-w360dp-h620dp-mdpi")
class DeviceLinkActivityScreenshotTest : ShotsComposeTest() {
    @get:Rule val clock = ShotsClockRule()

    /** The light section distinguishes a pending request, linking progress and a completed link. */
    @Test fun activityLight() {
        capture(
            name = "device_link_activity_light",
            states =
                listOf(
                    DeviceLinkAttemptStateFfi.Pending,
                    DeviceLinkAttemptStateFfi.Linking,
                    DeviceLinkAttemptStateFfi.Linked,
                ),
        )
    }

    /** The dark section covers inability to link, a timeout and a cancellation handled elsewhere. */
    @Test fun activityDark() {
        capture(
            name = "device_link_activity_dark",
            states =
                listOf(
                    DeviceLinkAttemptStateFfi.CannotLink,
                    DeviceLinkAttemptStateFfi.Ended(DeviceLinkEndReasonFfi.TIMED_OUT),
                    DeviceLinkAttemptStateFfi.Ended(DeviceLinkEndReasonFfi.CANCELLED_ELSEWHERE),
                ),
            look = ShotsLook.Dark,
        )
    }

    /** Arabic at double font scale keeps longer terminal statuses and receipt times readable on true black. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h1000dp-mdpi")
    fun activityAmoledRtlLargeFont() {
        capture(
            name = "device_link_activity_amoled_rtl_large_font",
            states =
                listOf(
                    DeviceLinkAttemptStateFfi.Ended(DeviceLinkEndReasonFfi.UPDATE_OTHER_DEVICE),
                    DeviceLinkAttemptStateFfi.Ended(DeviceLinkEndReasonFfi.VERIFICATION_FAILED),
                    DeviceLinkAttemptStateFfi.Linked,
                ),
            look = ShotsLook.AmoledLargeRtl,
        )
    }

    /** Renders the real section within the real settings scaffold without unrelated roster content. */
    private fun capture(
        name: String,
        states: List<DeviceLinkAttemptStateFfi>,
        look: ShotsLook = ShotsLook.Light,
    ) {
        val attempts =
            states.mapIndexed { index, state ->
                DeviceLinkAttemptFfi("attempt-$index", 1_794_484_800uL - index.toULong() * 3_600uL, state)
            }
        val view = deviceLinkActivityView(attempts, emptyList())
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = look.darkTheme,
                amoled = look.amoled,
                fontScale = look.fontScale,
                layoutDirection = if (look.rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                SettingsScaffold(title = stringResource(R.string.linked_devices), onBack = {}) {
                    SettingsList { linkedDevicesActivity(view) }
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
