package dev.ipf.whitenoise.android.ui.settings

import androidx.activity.ComponentDialog
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.UsageDiagnosticsDecisionFfi
import dev.ipf.whitenoise.android.state.AppLockPasscodeKind
import dev.ipf.whitenoise.android.state.DeviceEraseResult
import dev.ipf.whitenoise.android.ui.common.AppLockPasscodeCover
import dev.ipf.whitenoise.android.ui.common.AppLockPasscodeCoverState
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsScaledTheme
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class AppLockPasscodeScreenshotTest : ShotsComposeV2Test() {
    /** A device without a screen lock must still offer White Noise setup. */
    @Test fun appLockChoicesAndSetupWithoutDeviceCredential() {
        val state =
            privacyAppState(
                decision = UsageDiagnosticsDecisionFfi.DECLINED,
                preferencesName = "app-lock-passcode-shot",
            )
        composeRule.setContent {
            ShotsTheme {
                AppLockSettingsScreen(
                    appState = state,
                    onBack = {},
                    deviceCredentialAvailableOverride = false,
                    strongBiometricAvailableOverride = false,
                )
            }
        }
        composeRule.onNodeWithTag("app_lock.method.device").assertIsNotEnabled()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/app_lock_methods_no_device_lock.png")
        composeRule.onNodeWithTag("app_lock.method.passcode").performClick()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/app_lock_passcode_setup.png")
    }

    /** Exercise the two confirmations and a declined Android reset without deleting test data. */
    @Test fun passcodeCoverAndLocalRecoveryAmoled() {
        var eraseRequests = 0
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                AppLockPasscodeCover(
                    state = AppLockPasscodeCoverState(canOfferBiometrics = true),
                    onSubmitPasscode = {},
                    onConfirmLocalErase = {
                        eraseRequests += 1
                        DeviceEraseResult.Refused
                    },
                )
            }
        }
        composeRule.onNodeWithTag("app.lock").captureRoboImage("src/test/snapshots/app_lock_passcode_cover_amoled.png")
        composeRule.onNodeWithTag("app.lock.forgot").performClick()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/app_lock_passcode_recovery_amoled.png")
        composeRule.onNodeWithTag("app.lock.forgot.continue").performClick()
        composeRule.onNodeWithTag("app.lock.forgot.confirm").assertIsNotEnabled()
        composeRule.onNodeWithTag("app.lock.forgot.keyword").performTextInput("ERASE")
        composeRule.onNodeWithTag("app.lock.forgot.confirm").performClick()
        composeRule.onNodeWithText("Could not clear app data").assertExists()
        composeRule.runOnIdle { assertEquals(1, eraseRequests) }
    }

    /** Losing focus during cleanup requires a fresh typed confirmation. No background retry may erase data. */
    @Test fun deferredEraseRequiresFreshConfirmationAndKeepsTheCoverLocked() {
        var requests = 0
        val pending = CompletableDeferred<DeviceEraseResult>()
        composeRule.setContent {
            ShotsTheme {
                AppLockPasscodeCover(
                    state = AppLockPasscodeCoverState(),
                    onSubmitPasscode = { error("Recovery must never unlock the app") },
                    onConfirmLocalErase = {
                        requests += 1
                        if (requests == 1) pending.await() else DeviceEraseResult.Requested
                    },
                )
            }
        }
        composeRule.onNodeWithTag("app.lock.forgot").performClick()
        composeRule.onNodeWithTag("app.lock.forgot.continue").performClick()
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.runOnIdle { assertEquals(0, requests) }
        composeRule.onNodeWithTag("app.lock.forgot").performClick()
        composeRule.onNodeWithTag("app.lock.forgot.continue").performClick()
        composeRule.onNodeWithTag("app.lock.forgot.keyword").performTextInput("ERASE")
        composeRule.onNodeWithTag("app.lock.forgot.confirm").performClick()
        composeRule.onNodeWithTag("app.lock.forgot.confirm").assertDoesNotExist()
        composeRule.runOnIdle {
            (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed()
        }
        composeRule.onNode(isDialog()).assertExists()
        composeRule.runOnIdle {
            assertEquals(1, requests)
            pending.complete(DeviceEraseResult.AwaitingWindow)
        }
        composeRule.onNodeWithText("Could not clear app data").assertExists()
        composeRule.onNodeWithTag("app.lock.forgot.confirm").assertIsNotEnabled()
        composeRule.runOnIdle { assertEquals(1, requests) }
        composeRule.onNodeWithTag("app.lock.forgot.keyword").performTextInput("ERASE")
        composeRule.onNodeWithTag("app.lock.forgot.confirm").performClick()
        composeRule.onNode(isDialog()).assertDoesNotExist()
        composeRule.onNodeWithTag("app.lock").assertExists()
        composeRule.runOnIdle { assertEquals(2, requests) }
    }

    /** Keep the countdown legible with a narrow right-to-left layout and enlarged text. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w320dp-h780dp-mdpi")
    fun passphraseWaitAtTwoTimesFontScaleRtl() {
        composeRule.setContent {
            ShotsScaledTheme(darkTheme = true, amoled = true, fontScale = 2f, layoutDirection = LayoutDirection.Rtl) {
                AppLockPasscodeCover(
                    state =
                        AppLockPasscodeCoverState(
                            kind = AppLockPasscodeKind.Passphrase,
                            lockoutRemainingMillis = 30_000L,
                        ),
                    onSubmitPasscode = {},
                )
            }
        }
        composeRule.onNodeWithTag("app.unlock").assertIsNotEnabled()
        composeRule
            .onNodeWithTag("app.lock")
            .captureRoboImage("src/test/snapshots/app_lock_passcode_wait_rtl_large.png")
    }
}
