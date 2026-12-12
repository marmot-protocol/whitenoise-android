package dev.ipf.whitenoise.android.ui.screenshot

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
import dev.ipf.whitenoise.android.ui.devices.DEVICE_LINK_DID_NOT_START_TAG
import dev.ipf.whitenoise.android.ui.devices.DEVICE_LINK_SOMEONE_ASKED_TAG
import dev.ipf.whitenoise.android.ui.devices.DEVICE_LINK_WITH_ME_TAG
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkConsentGate
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkConsentPage
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkConsentProfile
import dev.ipf.whitenoise.android.ui.devices.fixtureCode
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager

@Config(qualifiers = "en-rUS-w360dp-h900dp-mdpi")
class DeviceLinkConsentScreenshotTest : ShotsComposeTest() {
    /** Approving an incoming device link fails closed when no screen lock is configured (#4296). */
    @Test fun noScreenLockCannotRevealTheComparison() {
        val biometricManager = RuntimeEnvironment.getApplication().getSystemService(BiometricManager::class.java)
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
        composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).assertIsDisplayed()
        val lockRequired = RuntimeEnvironment.getApplication().getString(R.string.link_consent_lock_required)
        composeRule.onNodeWithText(lockRequired).assertIsDisplayed()
        composeRule.onNodeWithText("Comparison").assertDoesNotExist()
    }

    @Test fun beforeCredential() {
        composeRule.setContent {
            WhiteNoiseTheme {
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
        composeRule.onRoot().captureRoboImage("src/test/snapshots/device_link_consent_light.png")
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

    @Test
    fun lockRequiredAmoled() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                DeviceLinkConsentPage(
                    profile = DeviceLinkConsentProfile("Work profile", "work", null),
                    time = "2:18 PM",
                    onCall = false,
                    canContinue = true,
                    error = R.string.link_consent_lock_required,
                    onContinue = {},
                    onClose = {},
                    onReport = {},
                )
            }
        }
        composeRule.onNodeWithTag(DEVICE_LINK_WITH_ME_TAG).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/device_link_consent_lock_required_amoled.png")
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
