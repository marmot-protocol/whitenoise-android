package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.whitenoise.android.ui.devices.DEVICE_LINK_DID_NOT_START_TAG
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkRequestBanner
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkRequestContent
import dev.ipf.whitenoise.android.ui.devices.fixtureCode
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** The chat list's link request notice, its repeated-request warning, and the warning step it opens. */
@Config(qualifiers = "en-rUS-w360dp-h900dp-mdpi")
class DeviceLinkRequestNoticeScreenshotTest : ShotsComposeTest() {
    /** A device asking to link to the active profile. */
    @Test fun noticeLight() = notice("device_link_request_notice_light", repeated = false, profileName = null)

    /** A device asking to link to another profile, in dark theme, RTL and large text. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h900dp-mdpi")
    fun noticeOtherProfileDarkRtlLargeFont() {
        notice(
            "device_link_request_notice_other_profile_dark_rtl_large_font",
            false,
            "Work profile",
            rtl = true,
            dark = true,
        )
    }

    /** Repeated requests on the active profile turn the notice into a warning. */
    @Test fun repeatedNoticeLight() {
        notice("device_link_request_repeated_notice_light", repeated = true, profileName = null)
    }

    /** The warning in RTL at double font scale wraps its text and actions without clipping. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h900dp-mdpi")
    fun repeatedNoticeRtlLargeFont() {
        notice("device_link_request_repeated_notice_rtl_large_font", true, null, true)
    }

    /** A repeated request opened from the notice: no code and no Link, only Don't link and Review devices. */
    @Test fun repeatedRequestLight() = repeatedRequest("device_link_request_repeated_light")

    private fun notice(
        name: String,
        repeated: Boolean,
        profileName: String?,
        rtl: Boolean = false,
        dark: Boolean = false,
    ) {
        show(rtl, dark) { DeviceLinkRequestBanner(repeated, profileName, onReview = {}, onNotNow = {}) }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    private fun repeatedRequest(name: String) {
        val comparing = DeviceLinkPromptStateFfi.Comparing(fixtureCode())
        show(rtl = false) { DeviceLinkRequestContent(comparing, null, {}, {}, {}, repeated = true, onReport = {}) }
        composeRule.onNodeWithTag(DEVICE_LINK_DID_NOT_START_TAG).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    private fun show(
        rtl: Boolean,
        dark: Boolean = false,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, if (rtl) 2f else density.fontScale),
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = dark, content = content)
            }
        }
    }
}
