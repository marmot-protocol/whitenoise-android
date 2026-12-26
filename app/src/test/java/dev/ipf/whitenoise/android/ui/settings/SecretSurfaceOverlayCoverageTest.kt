package dev.ipf.whitenoise.android.ui.settings

import android.Manifest
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.ObscuredTouchGuard
import dev.ipf.whitenoise.android.ui.onboarding.SignInContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * Invariant gate for #5395: screens and dialogs that show or accept a private key enforce overlay hiding,
 * obscured-touch rejection and `FLAG_SECURE`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class SecretSurfaceOverlayCoverageTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Secret screens and dialogs retain `ProtectDialogInput` and `SecureFlagPolicy.SecureOn`. */
    @Test
    fun secretScreensAndDialogsRetainOverlayAndSecureFlagGuards() {
        val accountKeys = appModuleSource(ACCOUNT_KEYS).functionBody("AccountKeysScreen")
        assertTrue("SecureSecretSurface()" in accountKeys)
        assertTrue("ProtectDialogInput" in accountKeys)

        val dialogs = appModuleSource(ACCOUNT_KEYS_DIALOGS)
        val rawDialog = dialogs.functionBody("RawExportDialog")
        assertTrue("SecureFlagPolicy.SecureOn" in rawDialog)
        assertTrue("ProtectedDialogTitle" in rawDialog)
        assertTrue("ProtectedDialogTitle" in dialogs.functionBody("ExportPasswordDialog"))
        assertTrue("ProtectedDialogTitle" in dialogs.functionBody("EncryptedBackupResultDialog"))

        val signIn = appModuleSource(SIGN_IN)
        assertTrue("SecureSecretSurface()" in signIn.functionBody("SignInContent"))
        assertTrue("ProtectDialogInput" in signIn.functionBody("SignInContent"))
        val recoveryDialog = signIn.functionBody("SignInRecoveryConsentDialog")
        assertTrue("SecureFlagPolicy.SecureOn" in recoveryDialog)
        assertTrue("ProtectedDialogTitle" in recoveryDialog)
    }

    /** AccountKeysScreen enforces FLAG_SECURE, overlay hiding, and obscured-touch rejection, restoring on dispose. */
    @Test
    fun accountKeysScreenEnforcesOverlayAndSecureProtectionsAndRestoresOnDispose() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
        val originalCallback = composeRule.activity.window.callback
        val appState = WhiteNoiseAppState(composeRule.activity)
        var mounted by mutableStateOf(true)

        composeRule.setContent {
            WhiteNoiseTheme {
                if (mounted) AccountKeysScreen(appState = appState, onBack = {})
            }
        }

        val window = composeRule.activity.window
        composeRule.runOnIdle { assertTrue((window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0) }
        assertOverlayAndObscuredTouchBlocked(window)

        mounted = false
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertFalse(window.hasHideOverlayWindowsFlag())
            assertSame(originalCallback, window.callback)
            assertEquals(0, window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    /** Raw export, password, and encrypted-backup dialogs all enforce FLAG_SECURE + overlay/obscured-touch guards. */
    @Test
    fun accountKeysDialogsEnforceSecureFlagAndOverlayProtectionOnDialogWindows() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
        val ui = ProfileKeysUiState().apply { openRawExport() }

        composeRule.setContent {
            WhiteNoiseTheme {
                ProfileKeysDialogs(
                    ui = ui,
                    canExport = true,
                    onExport = { _, _ -> },
                    onCopyBackup = {},
                    onExportBackup = {},
                    cancelRawAuthentication = {},
                )
            }
        }

        assertSecureOverlayDialogWindow(checkNotNull(ShadowDialog.getLatestDialog()?.window))

        composeRule.runOnIdle {
            ui.cancelExport()
            ui.openEncryptedExport()
        }
        composeRule.waitForIdle()
        assertSecureOverlayDialogWindow(checkNotNull(ShadowDialog.getLatestDialog()?.window))

        composeRule.runOnIdle {
            ui.cancelExport()
            ui.encryptedBackup = PendingKeyExport(encrypted = true, content = "ncryptsec1test", createdAtMillis = 0L)
        }
        composeRule.waitForIdle()
        assertSecureOverlayDialogWindow(checkNotNull(ShadowDialog.getLatestDialog()?.window))
    }

    /** SignInContent enforces FLAG_SECURE, overlay hiding, and obscured-touch rejection, restoring them on dispose. */
    @Test
    fun signInContentEnforcesOverlayAndSecureProtectionsAndRestoresOnDispose() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
        val originalCallback = composeRule.activity.window.callback
        var mounted by mutableStateOf(true)
        var showConsent by mutableStateOf(false)

        composeRule.setContent {
            WhiteNoiseTheme {
                if (mounted) {
                    SignInContent(
                        identity = "",
                        busy = false,
                        errorRes = null,
                        onIdentityChange = {},
                        onErrorChange = {},
                        onBack = {},
                        onSignIn = {},
                        recoveryConsentVisible = showConsent,
                    )
                }
            }
        }

        val window = composeRule.activity.window
        composeRule.runOnIdle { assertTrue((window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0) }
        assertOverlayAndObscuredTouchBlocked(window)

        showConsent = true
        composeRule.waitForIdle()
        assertSecureOverlayDialogWindow(checkNotNull(ShadowDialog.getLatestDialog()?.window))

        showConsent = false
        mounted = false
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertFalse(window.hasHideOverlayWindowsFlag())
            assertSame(originalCallback, window.callback)
            assertEquals(0, window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun assertSecureOverlayDialogWindow(window: Window) {
        composeRule.runOnIdle { assertTrue((window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0) }
        assertOverlayAndObscuredTouchBlocked(window, inDialog = true)
    }

    private fun assertOverlayAndObscuredTouchBlocked(
        window: Window,
        inDialog: Boolean = false,
    ) {
        val warning = composeRule.activity.getString(R.string.link_touch_blocked)
        composeRule.runOnIdle {
            assertTrue(window.hasHideOverlayWindowsFlag())
            assertTrue(window.callback is ObscuredTouchGuard)
            window.dispatchObscuredDown()
        }
        if (inDialog) {
            composeRule.onNode(hasText(warning) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        } else {
            composeRule.onNodeWithText(warning).assertIsDisplayed()
        }
    }

    private fun Window.hasHideOverlayWindowsFlag(): Boolean {
        val lpClass = WindowManager.LayoutParams::class.java
        val privateFlags = lpClass.getField("privateFlags").getInt(attributes)
        val flag = lpClass.getField("SYSTEM_FLAG_HIDE_NON_SYSTEM_OVERLAY_WINDOWS").getInt(null)
        return (privateFlags and flag) != 0
    }

    private fun Window.dispatchObscuredDown() {
        val now = SystemClock.uptimeMillis()
        val pointer = MotionEvent.PointerProperties().apply { id = 0 }
        val coords =
            MotionEvent.PointerCoords().apply {
                x = 12f
                y = 12f
            }
        val event =
            MotionEvent.obtain(
                now,
                now,
                MotionEvent.ACTION_DOWN,
                1,
                arrayOf(pointer),
                arrayOf(coords),
                0,
                0,
                1f,
                1f,
                0,
                0,
                0,
                MotionEvent.FLAG_WINDOW_IS_OBSCURED,
            )
        try {
            callback.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private companion object {
        const val ACCOUNT_KEYS = "src/main/java/dev/ipf/whitenoise/android/ui/settings/AccountKeysScreen.kt"
        const val ACCOUNT_KEYS_DIALOGS = "src/main/java/dev/ipf/whitenoise/android/ui/settings/AccountKeysDialogs.kt"
        const val SIGN_IN = "src/main/java/dev/ipf/whitenoise/android/ui/onboarding/SignInScreen.kt"
    }
}
