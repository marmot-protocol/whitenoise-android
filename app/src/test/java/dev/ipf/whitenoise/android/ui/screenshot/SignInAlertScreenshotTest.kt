package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.CompromiseWarningItemFfi
import dev.ipf.marmotkit.CompromiseWarningReasonFfi
import dev.ipf.whitenoise.android.state.SignInAlertTier
import dev.ipf.whitenoise.android.ui.devices.CompromiseAlertContent
import dev.ipf.whitenoise.android.ui.devices.SignInAlertBanner
import dev.ipf.whitenoise.android.ui.profile.ProfileReadiness
import dev.ipf.whitenoise.android.ui.settings.AccountHubGroup
import org.junit.Test
import org.robolectric.annotation.Config

/** The chat list's sign-in banner and red card, the full-screen compromise alert, and the Devices row badge. */
@Config(qualifiers = "en-rUS-w360dp-h640dp-mdpi")
class SignInAlertScreenshotTest : ShotsComposeTest() {
    /** The neutral banner for a new sign-in to review. */
    @Test fun reviewBannerLight() {
        show { Banner(SignInAlertTier.Review) }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/sign_in_alert_review_banner_light.png")
    }

    /** The red card while the compromise warning is open, with both reasons. */
    @Test fun compromiseCardLight() {
        show { Banner(SignInAlertTier.Compromise) }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/sign_in_alert_compromise_card_light.png")
    }

    /** The red card in RTL at double font scale on true-black surfaces. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h1400dp-mdpi")
    fun compromiseCardAmoledRtlLargeFont() {
        show(dark = true, amoled = true, rtl = true) { Banner(SignInAlertTier.Compromise) }
        composeRule.onRoot().captureRoboImage(
            "src/test/snapshots/sign_in_alert_compromise_card_amoled_rtl_large_font.png",
        )
    }

    /** The full-screen alert with its reasons, steps and three actions. */
    @Test
    @Config(qualifiers = "en-rUS-w360dp-h900dp-mdpi")
    fun compromiseAlertLight() {
        show { Alert() }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/sign_in_alert_compromise_alert_light.png")
    }

    /** The Account hub's Devices row with the review dot, then with the warning dot. */
    @Test fun devicesRowBadgesLight() {
        show { Rows() }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/sign_in_alert_devices_row_badges_light.png")
    }

    @Composable
    private fun Banner(tier: SignInAlertTier) {
        SignInAlertBanner(tier = tier, warning = WARNING, hiding = false, onReview = {}, onHide = {})
    }

    @Composable
    private fun Alert() {
        CompromiseAlertContent(warning = WARNING, hiding = false, onReview = {}, onHide = {}, onNotNow = {})
    }

    @Composable
    private fun Rows() {
        Column {
            listOf(SignInAlertTier.Review, SignInAlertTier.Compromise).forEach { tier ->
                AccountHubGroup(
                    ProfileReadiness.Loading,
                    onOpenLinkedDevices = {},
                    onOpenDetail = {},
                    devicesTier = tier,
                )
            }
        }
    }

    /** Renders [content] on the theme's background, right to left at double font scale when [rtl]. */
    private fun show(
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = dark,
                amoled = amoled,
                fontScale = if (rtl) 2f else 1f,
                layoutDirection = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                Surface(color = MaterialTheme.colorScheme.background) { content() }
            }
        }
    }

    private companion object {
        val WARNING =
            listOf(
                CompromiseWarningItemFfi(CompromiseWarningReasonFfi.REJECTED_SIGN_IN, "a", null, 1u),
                CompromiseWarningItemFfi(CompromiseWarningReasonFfi.FOREIGN_OWN_SLOT_KEY_PACKAGE, "b", "ref", 2u),
            )
    }
}
