package dev.ipf.whitenoise.android.ui.screenshot

import android.app.KeyguardManager
import android.hardware.biometrics.BiometricManager
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.DeviceLinkPromptFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.devices.DEVICE_LINK_CONSENT_FAILED_TAG
import dev.ipf.whitenoise.android.ui.devices.DEVICE_LINK_DID_NOT_START_TAG
import dev.ipf.whitenoise.android.ui.devices.DEVICE_LINK_SOMEONE_ASKED_TAG
import dev.ipf.whitenoise.android.ui.devices.DEVICE_LINK_WITH_ME_TAG
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkConsentGate
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkConsentPage
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkConsentProfile
import dev.ipf.whitenoise.android.ui.devices.fixtureCode
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import org.robolectric.shadows.ShadowKeyguardManager

@Config(qualifiers = "en-rUS-w360dp-h900dp-mdpi")
class DeviceLinkConsentScreenshotTest : ShotsComposeTest() {
    /** Approving an incoming device link proceeds without requiring a screen lock when none is configured. */
    @Test fun noScreenLockAllowsRevealingTheComparison() {
        val app = RuntimeEnvironment.getApplication()
        val keyguardManager = app.getSystemService(KeyguardManager::class.java)
        Shadow.extract<ShadowKeyguardManager>(keyguardManager).setIsDeviceSecure(false)
        val biometricManager = app.getSystemService(BiometricManager::class.java)
        Shadow.extract<ShadowBiometricManager>(biometricManager).setCanAuthenticate(false)
        composeRule.setContent {
            WhiteNoiseTheme {
                DeviceLinkConsentGate(
                    prompt =
                        DeviceLinkPromptFfi(
                            promptId = "request",
                            slotIdHex = null,
                            requestedAt = 1u,
                            state = DeviceLinkPromptStateFfi.Comparing(fixtureCode()),
                        ),
                    profile = DeviceLinkConsentProfile("Work profile", "work", null),
                    stillCurrent = { true },
                    onClose = {},
                    onReport = {},
                ) { Text("Comparison") }
            }
        }
        composeRule.onNodeWithText("Comparison").assertDoesNotExist()
        composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).performClick()
        composeRule.onNodeWithText("Comparison").assertIsDisplayed()
    }

    /** Both reasons reject the request without starting authentication or showing the emoji. */
    @Test fun beforeCredential() {
        var reports = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                DeviceLinkConsentPage(
                    profile = DeviceLinkConsentProfile("Work profile", "work", null),
                    time = "2:18 PM",
                    onCall = false,
                    canContinue = true,
                    error = null,
                    onContinue = { error("Rejecting a link must not continue") },
                    onClose = {},
                    onReport = { reports++ },
                )
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/device_link_consent_light.png")
        composeRule.onNodeWithTag(DEVICE_LINK_DID_NOT_START_TAG).assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, reports) }
        composeRule.onNodeWithTag(DEVICE_LINK_SOMEONE_ASKED_TAG).assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(2, reports) }
    }

    @Test
    fun beforeCredentialAmoled() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                DeviceLinkConsentPage(
                    profile = DeviceLinkConsentProfile("Work profile", "work", null),
                    time = "2:18 PM",
                    onCall = false,
                    canContinue = true,
                    error = null,
                    onContinue = {},
                    onClose = {},
                    onReport = {},
                )
            }
        }
        composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/device_link_consent_amoled.png")
    }

    /** An unlock interrupted during the prompt names its reason above the actions on true-black surfaces. */
    @Test
    fun authErrorAmoled() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                DeviceLinkConsentPage(
                    profile = DeviceLinkConsentProfile("Work profile", "work", null),
                    time = "2:18 PM",
                    onCall = false,
                    canContinue = true,
                    error = R.string.device_unlock_interrupted,
                    onContinue = {},
                    onClose = {},
                    onReport = {},
                )
            }
        }
        composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(DEVICE_LINK_CONSENT_FAILED_TAG).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/device_link_consent_error_amoled.png")
    }

    /** The note that leaving the app locked the request again wraps in RTL at a large font in dark theme. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h2200dp-mdpi")
    fun relockedDarkRtlAtLargeFont() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true) {
                CompositionLocalProvider(
                    LocalDensity provides Density(1f, fontScale = 1.8f),
                    LocalLayoutDirection provides LayoutDirection.Rtl,
                ) {
                    DeviceLinkConsentPage(
                        profile = DeviceLinkConsentProfile("Work profile", "work", null),
                        time = "2:18 PM",
                        onCall = false,
                        canContinue = true,
                        error = R.string.link_consent_relocked,
                        onContinue = {},
                        onClose = {},
                        onReport = {},
                    )
                }
            }
        }
        composeRule.onNodeWithTag(DEVICE_LINK_CONSENT_FAILED_TAG).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/device_link_consent_relocked_dark_rtl_large_font.png")
    }

    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h2200dp-mdpi")
    fun onCallRtlAtLargeFont() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true) {
                CompositionLocalProvider(
                    LocalDensity provides Density(1f, fontScale = 1.8f),
                    LocalLayoutDirection provides LayoutDirection.Rtl,
                ) {
                    DeviceLinkConsentPage(
                        profile = DeviceLinkConsentProfile("Work profile", "work", null),
                        time = "2:18 PM",
                        onCall = true,
                        canContinue = false,
                        error = null,
                        onContinue = {},
                        onClose = {},
                        onReport = {},
                    )
                }
            }
        }
        composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithTag(DEVICE_LINK_DID_NOT_START_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(DEVICE_LINK_SOMEONE_ASKED_TAG).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/device_link_consent_dark_rtl_large_font.png")
    }
}
