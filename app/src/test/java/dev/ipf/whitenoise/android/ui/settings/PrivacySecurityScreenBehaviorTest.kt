package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.UsageDiagnosticsDecisionFfi
import dev.ipf.whitenoise.android.state.AppLockDelay
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.defaultDisappearingMessagesSeconds
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Behaviour contract of Privacy & security: switches write their preferences, lock rows follow device state. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1600dp-mdpi")
class PrivacySecurityScreenBehaviorTest {
    @get:Rule
    val composeRule = createComposeRule()
    private var backCount = 0
    private var diagnosticsOpened = 0

    /** Screen security and Incognito keyboard write their preferences on tap. */
    @Test fun screenSecurityAndIncognitoWritePreferences() {
        val state = privacyState(UsageDiagnosticsDecisionFfi.DECLINED, "privacy-behaviour-switches")
        show(state, secure = false)
        composeRule.onNodeWithText("Screen security").performClick()
        composeRule.runOnIdle { assertFalse(state.allowChatScreenshotsInChats) }
        composeRule.onNodeWithText("Incognito keyboard").performClick()
        composeRule.runOnIdle { assertFalse(state.forceIncognitoKeyboard) }
    }

    /** App lock offers its own passcode on devices without an Android screen lock. */
    @Test fun withoutDeviceCredentialWhiteNoisePasscodeIsStillAvailable() {
        val state = privacyState(UsageDiagnosticsDecisionFfi.DECLINED, "privacy-behaviour-insecure")
        show(state, secure = false)
        composeRule.onNodeWithTag("privacy.device_authentication").performClick()
        composeRule.onNodeWithTag("app_lock.method.device").assertIsNotEnabled()
        composeRule.onNodeWithText("Set a device screen lock first.").assertExists()
        composeRule.onNodeWithText("Open Android security settings").assertExists()
        composeRule.onNodeWithTag("app_lock.auto_lock").assertDoesNotExist()
        composeRule.onNodeWithTag("app_lock.method.passcode").assertIsEnabled().performClick()
        composeRule.onNodeWithText("Set White Noise passcode").assertExists()
    }

    /** With a credential and the lock on, weakening Auto-Lock or disabling App Lock requires a verified challenge. */
    @Test fun withCredentialAutoLockChoiceWritesTheDelay() {
        val state =
            privacyAppState(
                decision = UsageDiagnosticsDecisionFfi.DECLINED,
                preferencesName = "privacy-behaviour-secure",
                seedPreferences = { putBoolean("require_app_unlock", true) },
            )
        var allowChallenge = false
        var challengeRequests = 0
        val challenge =
            RawKeyExportAuthentication { onAuthenticated ->
                challengeRequests += 1
                if (allowChallenge) onAuthenticated()
            }
        show(state, secure = true, challenge = challenge)
        composeRule.onNodeWithTag("privacy.device_authentication").performClick()
        composeRule.onNodeWithText("Open Android security settings").assertDoesNotExist()
        composeRule.onNodeWithText("Immediately").assertExists()

        // Extending Auto-Lock or disabling App Lock fails closed when the challenge is cancelled/rejected.
        composeRule.onNodeWithTag("app_lock.auto_lock").performClick()
        composeRule.onNodeWithText("After 5 minutes").performClick()
        composeRule.runOnIdle {
            assertEquals(1, challengeRequests)
            assertEquals(AppLockDelay.Immediately, state.appLock.lockDelay)
        }
        composeRule.onNodeWithTag("app_lock.method.off").performClick()
        composeRule.runOnIdle {
            assertEquals(2, challengeRequests)
            assertTrue(state.appLock.required)
        }

        // Accepting the challenge allows extending Auto-Lock; tightening needs no extra challenge.
        allowChallenge = true
        composeRule.onNodeWithTag("app_lock.auto_lock").performClick()
        composeRule.onNodeWithText("After 5 minutes").performClick()
        composeRule.runOnIdle {
            assertEquals(3, challengeRequests)
            assertEquals(AppLockDelay.FiveMinutes, state.appLock.lockDelay)
        }
        composeRule.onNodeWithText("After 15 minutes").assertDoesNotExist()
        composeRule.onNodeWithText("After 5 minutes").assertExists()

        composeRule.onNodeWithTag("app_lock.auto_lock").performClick()
        composeRule.onNodeWithText("After 1 minute").performClick()
        composeRule.runOnIdle {
            assertEquals(3, challengeRequests)
            assertEquals(AppLockDelay.OneMinute, state.appLock.lockDelay)
        }

        // Disabling App Lock succeeds once the challenge authenticates.
        composeRule.onNodeWithTag("app_lock.method.off").performClick()
        composeRule.runOnIdle {
            assertEquals(4, challengeRequests)
            assertFalse(state.appLock.required)
        }
    }

    /** The Diagnostics & improvements row summarises the granted usage choice and opens the detail once per tap. */
    @Test fun diagnosticsRowSummarisesAndOpens() {
        val state = privacyState(UsageDiagnosticsDecisionFfi.GRANTED, "privacy-behaviour-granted")
        show(state, secure = false)
        composeRule.onNodeWithText("Usage").assertExists()
        composeRule.onNodeWithText("Diagnostics & improvements").performClick()
        composeRule.runOnIdle {
            assertEquals(1, diagnosticsOpened)
            assertEquals(0, backCount)
        }
    }

    /** Check the diagnostics summary separately from the App lock status. */
    @Test fun declinedReceiptSummarisesAsOff() {
        val state = privacyState(UsageDiagnosticsDecisionFfi.DECLINED, "privacy-behaviour-declined")
        show(state, secure = false)
        composeRule.onNode(hasText("Off") and hasAnyAncestor(hasTestTag("privacy.diagnostics.group"))).assertExists()
    }

    /** The account default starts Off and applies the chosen duration on tap. */
    @Test fun defaultDisappearingMessagesPickerSavesForTheActiveAccount() {
        val state = privacyState(UsageDiagnosticsDecisionFfi.DECLINED, "privacy-behaviour-disappearing")
        show(state, secure = false)
        composeRule.onNodeWithText("Default disappearing messages").performClick()
        composeRule.runOnIdle { assertEquals(0L, state.defaultDisappearingMessagesSeconds()) }
        composeRule.onNodeWithText("1 week").performClick()
        composeRule.runOnIdle { assertEquals(604_800L, state.defaultDisappearingMessagesSeconds()) }
        composeRule.onNodeWithText("1 week", substring = true).assertExists()
    }

    /** Blocked users is listed, on the screen and in Settings search, only while someone is blocked. */
    @Test fun blockedUsersRowAppearsOnlyWhileSomeoneIsBlocked() {
        val state = privacyState(UsageDiagnosticsDecisionFfi.GRANTED, "privacy-behaviour-blocked")
        show(state, secure = false)
        composeRule.onNodeWithTag(BLOCKED_USERS_GROUP).assertDoesNotExist()
        composeRule.runOnIdle { assertTrue(state.blockedUsersHiddenFromSearch()) }
        composeRule.runOnIdle {
            state.runtimeMirrors.blocks.install(
                BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi("a".repeat(64), isPrivate = false, createdAtMs = 1L))),
            )
        }
        composeRule.onNodeWithTag(BLOCKED_USERS_GROUP).assertExists()
        composeRule.runOnIdle { assertFalse(state.blockedUsersHiddenFromSearch()) }
        composeRule.runOnIdle { state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(2uL, emptyList())) }
        composeRule.onNodeWithTag(BLOCKED_USERS_GROUP).assertDoesNotExist()
        composeRule.runOnIdle { state.runtimeMirrors.blocks.markUnavailable() }
        composeRule.onNodeWithTag(BLOCKED_USERS_GROUP).assertExists()
    }

    /** Whether Settings search currently leaves out the Blocked users row. */
    private fun WhiteNoiseAppState.blockedUsersHiddenFromSearch(): Boolean =
        BLOCKED_USERS_SEARCH_ID in settingsSearchEligibilitySnapshot(this, pushAvailable = true).hiddenIds

    /** The shared privacy fake on its own preference file. */
    private fun privacyState(
        decision: UsageDiagnosticsDecisionFfi,
        preferencesName: String,
    ) = privacyAppState(decision, preferencesName = preferencesName)

    /** Renders the screen in the light theme after the native privacy values are loaded. */
    private fun show(
        state: WhiteNoiseAppState,
        secure: Boolean,
        challenge: RawKeyExportAuthentication? = null,
    ) {
        runBlocking { state.refreshSecurityPrivacySettings() }
        composeRule.setUiOtherContent(darkTheme = false) {
            var appLockOpened by remember { mutableStateOf(false) }
            if (appLockOpened) {
                AppLockSettingsScreen(
                    appState = state,
                    onBack = { appLockOpened = false },
                    deviceCredentialAvailableOverride = secure,
                    strongBiometricAvailableOverride = false,
                    appLockChallenge = challenge,
                )
            } else {
                DevicePrivacyScreen(
                    appState = state,
                    onBack = { backCount++ },
                    onOpenAppLock = { appLockOpened = true },
                    onOpenDiagnostics = { diagnosticsOpened++ },
                    credentialAvailableOverride = secure,
                )
            }
        }
    }

    private companion object {
        const val BLOCKED_USERS_GROUP = "privacy.blocked_users.group"
        const val BLOCKED_USERS_SEARCH_ID = "DevicePrivacy.blocked_users"
    }
}
