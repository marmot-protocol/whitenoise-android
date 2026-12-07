package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.CompromiseWarningItemFfi
import dev.ipf.marmotkit.CompromiseWarningReasonFfi
import dev.ipf.whitenoise.android.state.SignInAlertTier
import dev.ipf.whitenoise.android.ui.devices.CompromiseAlertContent
import dev.ipf.whitenoise.android.ui.devices.SignInAlertBanner
import dev.ipf.whitenoise.android.ui.profile.ProfileReadiness
import dev.ipf.whitenoise.android.ui.settings.AccountHubGroup
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The chat list's sign-in banner and red card, the full-screen compromise alert, and the Devices row badge. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h640dp-mdpi")
class SignInAlertScreenshotTest {
    @get:Rule val compose = createComposeRule()

    /** The neutral banner for a new sign-in to review. */
    @Test
    fun reviewBannerLight() {
        show { Banner(SignInAlertTier.Review) }
        compose.onRoot().captureRoboImage("src/test/snapshots/sign_in_alert_review_banner_light.png")
    }

    /** The red card while the compromise warning is open, with both reasons. */
    @Test
    fun compromiseCardLight() {
        show { Banner(SignInAlertTier.Compromise) }
        compose.onRoot().captureRoboImage("src/test/snapshots/sign_in_alert_compromise_card_light.png")
    }

    /** The full-screen alert with its reasons, steps and three actions. */
    @Test
    @Config(qualifiers = "en-rUS-w360dp-h900dp-mdpi")
    fun compromiseAlertLight() {
        show { Alert() }
        compose.onRoot().captureRoboImage("src/test/snapshots/sign_in_alert_compromise_alert_light.png")
    }

    /** The Account hub's Devices row with the review dot, then with the warning dot. */
    @Test
    fun devicesRowBadgesLight() {
        show { Rows() }
        compose.onRoot().captureRoboImage("src/test/snapshots/sign_in_alert_devices_row_badges_light.png")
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

    /** Renders [content] on the light theme's background. */
    private fun show(content: @Composable () -> Unit) {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, density.fontScale),
                LocalLayoutDirection provides LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = false, amoled = false) {
                    Surface(color = MaterialTheme.colorScheme.background) { content() }
                }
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
