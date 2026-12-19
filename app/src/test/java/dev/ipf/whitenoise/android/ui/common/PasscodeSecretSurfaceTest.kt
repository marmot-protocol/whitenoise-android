package dev.ipf.whitenoise.android.ui.common

import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.settings.AppLockPasscodeSetupDialog
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Check the actual Compose root of each input, including dialogs with their own window. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w400dp-h800dp-mdpi")
class PasscodeSecretSurfaceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun coverRemainsProtectedWhenRevealedAndReleasesProtectionOnDismissal() {
        var mounted by mutableStateOf(true)
        rule.setContent {
            WhiteNoiseTheme {
                if (mounted) AppLockPasscodeCover(AppLockPasscodeCoverState(), onSubmitPasscode = {})
            }
        }
        val host = assertProtected("app.lock.passcode.input")
        rule.onNodeWithContentDescription(rule.activity.getString(R.string.app_lock_show_passcode)).performClick()
        rule.onNodeWithContentDescription(rule.activity.getString(R.string.app_lock_hide_passcode)).assertExists()
        assertProtected("app.lock.passcode.input")
        mounted = false
        rule.runOnIdle {
            assertFalse(host.importantForAutofill == View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS)
            assertFalse(host.isAccessibilityDataSensitive)
        }
    }

    @Test fun setupProtectsBothFieldsOnTheDialogHost() {
        rule.setContent {
            WhiteNoiseTheme {
                AppLockPasscodeSetupDialog(changing = false, onDismiss = {}, onSave = { _, _ -> false })
            }
        }
        assertProtected("passcode.setup.first")
        assertProtected("passcode.setup.confirm")
    }

    @Test fun sensitiveActionProtectsTheChallengeDialogHost() {
        val appLock = UiOtherFixtures.appState(rule.activity, null).appLock
        rule.setContent {
            WhiteNoiseTheme {
                PasscodeChallengeDialog(
                    titleRes = R.string.app_lock_passcode_auth_title,
                    appLock = appLock,
                    allowBiometricShortcut = false,
                    onDismiss = {},
                    onVerified = {},
                )
            }
        }
        assertProtected("passcode.challenge.input")
    }

    private fun assertProtected(tag: String): View {
        val root = rule.onNodeWithTag(tag).fetchSemanticsNode().root as View
        val host = root.parent as View
        rule.runOnIdle {
            assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS, host.importantForAutofill)
            assertFalse(root.isImportantForAutofill)
            assertTrue(root.isAccessibilityDataSensitive)
        }
        return host
    }
}
