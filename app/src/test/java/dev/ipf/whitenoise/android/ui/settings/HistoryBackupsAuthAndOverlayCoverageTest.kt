package dev.ipf.whitenoise.android.ui.settings

import android.Manifest
import android.app.Activity
import android.hardware.biometrics.BiometricPrompt
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.marmotkit.BackupRestorePhaseFfi
import dev.ipf.marmotkit.BackupRestoreStatusFfi
import dev.ipf.marmotkit.BackupSettingsFfi
import dev.ipf.marmotkit.RecoveryWordsFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.HistoryBackupsAccess
import dev.ipf.whitenoise.android.state.HistoryBackupsController
import dev.ipf.whitenoise.android.state.RecoveryWordsSetup
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.ObscuredTouchGuard
import dev.ipf.whitenoise.android.ui.onboarding.SignInContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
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
import javax.crypto.Cipher
import javax.crypto.KeyGenerator

/**
 * Invariant gate for #5395: History backups setup, phrase reveal/rotation, and turn-off require CryptoObject-bound
 * device-credential authentication, and secret screens/dialogs enforce overlay hiding, obscured-touch rejection, and
 * `FLAG_SECURE`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class HistoryBackupsAuthAndOverlayCoverageTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Production auth wiring binds all four History backups actions to `rememberDeviceCredentialChallenge`. */
    @Test
    fun historyBackupsAuthUsesCryptoBoundDeviceCredentialChallenges() {
        val authSource = appModuleSource(AUTH_FILE)
        val rememberAuth = authSource.functionBody("rememberHistoryBackupsActionAuth")
        assertTrue("rememberDeviceCredentialChallenge(R.string.history_backups_setup_auth_title" in rememberAuth)
        assertTrue("rememberDeviceCredentialChallenge(R.string.history_backups_new_words_auth_title" in rememberAuth)
        assertTrue("rememberDeviceCredentialChallenge(R.string.history_backups_reveal_auth_title" in rememberAuth)
        assertTrue("rememberDeviceCredentialChallenge(R.string.history_backups_turn_off_auth_title" in rememberAuth)
        assertTrue("Lifecycle.Event.ON_STOP" in rememberAuth)
        assertTrue("onDispose(auth::cancel)" in rememberAuth)

        val actionsBody = authSource.functionBody("rememberHistoryBackupsActions")
        assertTrue("HistoryBackupAuthAction.Setup" in actionsBody)
        assertTrue("HistoryBackupAuthAction.RotateWords" in actionsBody)
        assertTrue("HistoryBackupAuthAction.RevealWords" in actionsBody)
        assertTrue("HistoryBackupAuthAction.TurnOff" in actionsBody)

        val screenBody = appModuleSource(HISTORY_BACKUPS_SCREEN).functionBody("HistoryBackupsScreen")
        assertTrue("rememberHistoryBackupsActionAuth(" in screenBody)
        assertTrue("rememberHistoryBackupsActions(" in screenBody)
        assertTrue("ProtectDialogInput" in screenBody)
        assertFalse(
            "HistoryBackupsActions default reveal callback must fail closed",
            "onRevealWords: (onRevealed: () -> Unit) -> Unit = { it() }" in appModuleSource(HISTORY_BACKUPS_SCREEN),
        )
    }

    /** No production source outside `HistoryBackupsActionAuth` may call `beginSetup`, `turnOff`, or `beginWords`. */
    @Test
    fun noProductionSourceBypassesHistoryBackupsAuthGate() {
        val mainJavaRoot = appModuleFile("src/main/java")
        val ungatedBeginSetup = mutableListOf<String>()
        val ungatedTurnOff = mutableListOf<String>()
        val ungatedBeginWords = mutableListOf<String>()
        val allowedControllerFiles = setOf("HistoryBackupsActionAuth.kt", "HistoryBackupsController.kt")
        val allowedWordsFiles = setOf("HistoryBackupsController.kt", "HistoryBackups.kt", "AppStateHistoryBackups.kt")
        mainJavaRoot
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                val text = file.readText()
                val rel = file.relativeTo(mainJavaRoot).path
                if (".beginSetup(" in text || "::beginSetup" in text) {
                    if (file.name !in allowedControllerFiles) ungatedBeginSetup += rel
                }
                if ("HistoryBackupsController" in text && (".turnOff(" in text || "::turnOff" in text)) {
                    if (file.name !in allowedControllerFiles) ungatedTurnOff += rel
                }
                if (("beginWords(" in text || "beginRecoveryWords(" in text) && file.name !in allowedWordsFiles) {
                    ungatedBeginWords += rel
                }
            }
        assertEquals(emptyList<String>(), ungatedBeginSetup)
        assertEquals(emptyList<String>(), ungatedTurnOff)
        assertEquals(emptyList<String>(), ungatedBeginWords)
    }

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

        val historyBackups = appModuleSource(HISTORY_BACKUPS_SCREEN)
        assertTrue("ProtectDialogInput" in historyBackups.functionBody("HistoryBackupsScreen"))
        val contentBody = historyBackups.functionBody("HistoryBackupsContent")
        assertTrue("ProtectDialogInput" in contentBody)
        assertTrue("protectInput = true" in contentBody)

        val signIn = appModuleSource(SIGN_IN)
        assertTrue("SecureSecretSurface()" in signIn.functionBody("SignInContent"))
        assertTrue("ProtectDialogInput" in signIn.functionBody("SignInContent"))
        val recoveryDialog = signIn.functionBody("SignInRecoveryConsentDialog")
        assertTrue("SecureFlagPolicy.SecureOn" in recoveryDialog)
        assertTrue("ProtectedDialogTitle" in recoveryDialog)
    }

    /** Gate fails closed on unavailable, forged, cancelled, or retired auth without wedging retries. */
    @Test
    fun actionGateFailsClosedAndCancelsCleanlyAcrossInterleavings() {
        var canAuthorize = true
        var unavailableCount = 0
        val harness =
            ScriptedChallengeHarness(
                activity = composeRule.activity,
                canAuthorize = { canAuthorize },
                onFailed = { if (it == R.string.toast_app_lock_screen_lock_required) unavailableCount++ },
            )
        var setupRuns = 0
        var revealRuns = 0

        harness.available = false
        harness.gate.authorize(HistoryBackupAuthAction.Setup) { setupRuns++ }
        assertEquals(1, unavailableCount)
        assertEquals(0, setupRuns)

        harness.available = true
        harness.gate.authorize(HistoryBackupAuthAction.Setup) { setupRuns++ }
        harness.deliverForgedSuccess(HistoryBackupAuthAction.Setup)
        assertEquals(0, setupRuns)

        harness.gate.authorize(HistoryBackupAuthAction.Setup) { setupRuns++ }
        harness.gate.authorize(HistoryBackupAuthAction.Setup) { setupRuns++ }
        harness.deliverSuccess(HistoryBackupAuthAction.Setup)
        assertEquals(1, setupRuns)

        harness.gate.authorize(HistoryBackupAuthAction.Setup) { setupRuns++ }
        harness.gate.authorize(HistoryBackupAuthAction.RevealWords) { revealRuns++ }
        assertEquals(1, harness.cancelCount(HistoryBackupAuthAction.Setup))
        harness.deliverSuccess(HistoryBackupAuthAction.RevealWords)
        assertEquals(1, setupRuns)
        assertEquals(1, revealRuns)

        harness.gate.authorize(HistoryBackupAuthAction.RevealWords) { revealRuns++ }
        canAuthorize = false
        harness.deliverSuccess(HistoryBackupAuthAction.RevealWords)
        assertEquals(1, revealRuns)
    }

    /** Real coordinator cancels pending auth on stop, dispose, setup change, teardown, and owner/runtime mismatch. */
    @Test
    fun productionAuthCoordinatorCancelsOnStopDisposeTeardownAndOwnershipChange() {
        val lifecycleOwner = FakeLifecycleOwner(Lifecycle.State.RESUMED)
        val appState =
            WhiteNoiseAppState(
                context = composeRule.activity,
                draftStore = DraftStore.forContext(composeRule.activity),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = "acct-a",
            )
        val harness = ScriptedChallengeHarness(composeRule.activity)
        var mounted by mutableStateOf(true)
        var ownerKey by mutableStateOf<Pair<String?, Int>>("acct-a" to appState.runtimeGeneration)
        var setup by mutableStateOf<RecoveryWordsSetup?>(RecoveryWordsSetup(WORDS, listOf(2, 7)))
        var auth: HistoryBackupsActionAuth? = null
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                if (mounted) {
                    auth = rememberHistoryBackupsActionAuth(appState, ownerKey, setup, harness.prompts)
                }
            }
        }
        composeRule.waitForIdle()
        var committed = 0

        fun verifyDropsAfter(
            action: HistoryBackupAuthAction,
            expectedCancels: Int,
            invalidate: () -> Unit,
        ) {
            composeRule.runOnIdle { auth!!.authorize(action) { committed++ } }
            invalidate()
            composeRule.waitForIdle()
            harness.deliverSuccess(action)
            assertEquals(expectedCancels, harness.cancelCount(action))
            assertEquals(0, committed)
        }

        verifyDropsAfter(HistoryBackupAuthAction.Setup, expectedCancels = 1) {
            composeRule.runOnUiThread { lifecycleOwner.handleEvent(Lifecycle.Event.ON_STOP) }
            composeRule.waitForIdle()
            composeRule.runOnUiThread { lifecycleOwner.handleEvent(Lifecycle.Event.ON_RESUME) }
        }
        verifyDropsAfter(HistoryBackupAuthAction.RevealWords, expectedCancels = 1) { setup = null }
        verifyDropsAfter(HistoryBackupAuthAction.TurnOff, expectedCancels = 1) {
            composeRule.runOnIdle { appState.signOutInProgress = true }
        }
        composeRule.runOnIdle { appState.signOutInProgress = false }
        verifyDropsAfter(HistoryBackupAuthAction.RotateWords, expectedCancels = 1) {
            ownerKey = "acct-b" to (appState.runtimeGeneration + 1)
        }
        composeRule.runOnIdle { auth!!.authorize(HistoryBackupAuthAction.Setup) { committed++ } }
        assertEquals(0, committed)
        ownerKey = "acct-a" to appState.runtimeGeneration
        composeRule.waitForIdle()
        verifyDropsAfter(HistoryBackupAuthAction.Setup, expectedCancels = 2) { mounted = false }
    }

    /** Setup and phrase reveal (including after ON_STOP auto-hide) require verified CryptoObject authentication. */
    @Test
    fun historyBackupsSetupAndRevealRequireVerifiedAuth() =
        runTest {
            shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
            val lifecycleOwner = FakeLifecycleOwner(Lifecycle.State.RESUMED)
            val fake = FakeHistoryBackupsAccess()
            val controller = HistoryBackupsController(fake, scope = this).apply { refresh() }
            advanceUntilIdle()
            val harness = ScriptedChallengeHarness(composeRule.activity)
            mountHistoryBackupsContent(controller, harness, lifecycleOwner)

            assertOverlayAndObscuredTouchBlocked(composeRule.activity.window)

            composeRule.onNodeWithTag("history_backups.status").performClick()
            harness.deliverCancel(HistoryBackupAuthAction.Setup)
            advanceUntilIdle()
            assertEquals(0, fake.begun)

            composeRule.onNodeWithTag("history_backups.status").performClick()
            harness.deliverSuccess(HistoryBackupAuthAction.Setup)
            advanceUntilIdle()
            composeRule.waitForIdle()
            assertEquals(1, fake.begun)
            composeRule.onNodeWithText("alpha").assertDoesNotExist()
            composeRule.onNodeWithTag("history_backups.copy_words").assertDoesNotExist()

            composeRule.onNodeWithTag("history_backups.reveal_words").performClick()
            harness.deliverForgedSuccess(HistoryBackupAuthAction.RevealWords)
            composeRule.waitForIdle()
            composeRule.onNodeWithText("alpha").assertDoesNotExist()

            composeRule.onNodeWithTag("history_backups.reveal_words").performClick()
            harness.deliverSuccess(HistoryBackupAuthAction.RevealWords)
            composeRule.waitForIdle()
            composeRule.onNodeWithText("alpha").assertIsDisplayed()
            composeRule.onNodeWithTag("history_backups.copy_words").assertIsDisplayed()

            composeRule.runOnUiThread { lifecycleOwner.handleEvent(Lifecycle.Event.ON_STOP) }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("alpha").assertDoesNotExist()
            composeRule.runOnUiThread { lifecycleOwner.handleEvent(Lifecycle.Event.ON_RESUME) }
            composeRule.onNodeWithTag("history_backups.reveal_words").performClick()
            composeRule.onNodeWithText("alpha").assertDoesNotExist()
            harness.deliverSuccess(HistoryBackupAuthAction.RevealWords)
            composeRule.waitForIdle()
            composeRule.onNodeWithText("alpha").assertIsDisplayed()
        }

    /** Cancelling setup immediately re-masks words, hides copy, and blocks reveal while forgetWords() is suspended. */
    @Test
    fun cancellingSetupMasksWordsAndBlocksRevealWhileForgetWordsIsSuspended() =
        runTest {
            val lifecycleOwner = FakeLifecycleOwner(Lifecycle.State.RESUMED)
            val forgetGate = CompletableDeferred<Unit>()
            val fake = FakeHistoryBackupsAccess().apply { this.forgetGate = forgetGate }
            val controller = HistoryBackupsController(fake, scope = this).apply { refresh() }
            advanceUntilIdle()
            val harness = ScriptedChallengeHarness(composeRule.activity)
            mountHistoryBackupsContent(controller, harness, lifecycleOwner)

            composeRule.onNodeWithTag("history_backups.status").performClick()
            harness.deliverSuccess(HistoryBackupAuthAction.Setup)
            advanceUntilIdle()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("history_backups.reveal_words").performClick()
            harness.deliverSuccess(HistoryBackupAuthAction.RevealWords)
            composeRule.waitForIdle()
            composeRule.onNodeWithText("alpha").assertIsDisplayed()
            composeRule.onNodeWithTag("history_backups.copy_words").assertIsDisplayed()

            // Start cancellation while forgetWords() suspends: words immediately re-mask and reveal/copy stay blocked.
            composeRule.onNodeWithText(composeRule.activity.getString(R.string.cancel)).performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("alpha").assertDoesNotExist()
            composeRule.onNodeWithTag("history_backups.copy_words").assertDoesNotExist()
            composeRule.onNodeWithTag("history_backups.reveal_words").assertIsNotEnabled()

            forgetGate.complete(Unit)
            advanceUntilIdle()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("history_backups.setup").assertDoesNotExist()
        }

    /** Rotation and turn-off require verified auth, and the turn-off dialog protects its window against overlays. */
    @Test
    fun historyBackupsRotationAndTurnOffRequireVerifiedAuth() =
        runTest {
            shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
            val lifecycleOwner = FakeLifecycleOwner(Lifecycle.State.RESUMED)
            val fake =
                FakeHistoryBackupsAccess().apply {
                    settings = BackupSettingsFfi(enabled = true, thisDeviceWrites = true)
                }
            val controller = HistoryBackupsController(fake, scope = this).apply { refresh() }
            advanceUntilIdle()
            val harness = ScriptedChallengeHarness(composeRule.activity)
            mountHistoryBackupsContent(controller, harness, lifecycleOwner)

            composeRule.onNodeWithTag("history_backups.new_words").performClick()
            harness.deliverCancel(HistoryBackupAuthAction.RotateWords)
            advanceUntilIdle()
            assertEquals(0, fake.begun)

            composeRule.onNodeWithTag("history_backups.new_words").performClick()
            harness.deliverSuccess(HistoryBackupAuthAction.RotateWords)
            advanceUntilIdle()
            composeRule.waitForIdle()
            assertEquals(1, fake.begun)
            controller.cancelSetup()
            advanceUntilIdle()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("history_backups.status").performClick()
            composeRule.waitForIdle()
            assertOverlayAndObscuredTouchBlocked(checkNotNull(ShadowDialog.getLatestDialog()?.window), inDialog = true)
            composeRule.onNodeWithTag("confirmation.confirm").performClick()
            composeRule.waitForIdle()
            harness.deliverCancel(HistoryBackupAuthAction.TurnOff)
            advanceUntilIdle()
            assertEquals(0, fake.turnedOff)

            composeRule.onNodeWithTag("history_backups.status").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("confirmation.confirm").performClick()
            composeRule.waitForIdle()
            harness.deliverSuccess(HistoryBackupAuthAction.TurnOff)
            advanceUntilIdle()
            assertEquals(1, fake.turnedOff)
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

    private fun mountHistoryBackupsContent(
        controller: HistoryBackupsController,
        harness: ScriptedChallengeHarness,
        lifecycleOwner: FakeLifecycleOwner,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                    val state by controller.state.collectAsState()
                    val actions = rememberHistoryBackupsActions(controller, harness.gate)
                    HistoryBackupsContent(state = state, actions = actions, onBack = {})
                }
            }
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

    private class ScriptedChallengeHarness(
        activity: Activity,
        canAuthorize: () -> Boolean = { true },
        onFailed: (Int) -> Unit = {},
    ) {
        var available: Boolean = true
        private val cryptos = mutableMapOf<HistoryBackupAuthAction, BiometricPrompt.CryptoObject>()
        private val callbacks = mutableMapOf<HistoryBackupAuthAction, BiometricPrompt.AuthenticationCallback>()
        private val cancels = mutableMapOf<HistoryBackupAuthAction, Int>()

        val prompts: Map<HistoryBackupAuthAction, RawKeyExportAuthentication> =
            HistoryBackupAuthAction.entries.associateWith { action ->
                RawKeyExportPrompt(
                    activity = activity,
                    isCredentialAvailable = { available },
                    createCipher = { encryptCipher() },
                    authenticate = { _, _, crypto, signal, callback ->
                        cryptos[action] = crypto
                        callbacks[action] = callback
                        signal.setOnCancelListener {
                            cancels[action] = (cancels[action] ?: 0) + 1
                        }
                    },
                    onFailed = onFailed,
                )
            }

        val gate =
            HistoryBackupsActionGate(
                challengeFor = { checkNotNull(prompts[it]) },
                allChallenges = { prompts.values },
                canAuthorize = canAuthorize,
            )

        fun cancelCount(action: HistoryBackupAuthAction): Int = cancels[action] ?: 0

        fun deliverSuccess(action: HistoryBackupAuthAction) {
            checkNotNull(callbacks[action]).onAuthenticationSucceeded(authResult(cryptos[action]))
        }

        fun deliverForgedSuccess(action: HistoryBackupAuthAction) {
            checkNotNull(callbacks[action]).onAuthenticationSucceeded(
                authResult(BiometricPrompt.CryptoObject(encryptCipher())),
            )
        }

        fun deliverCancel(action: HistoryBackupAuthAction) {
            checkNotNull(callbacks[action])
                .onAuthenticationError(BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED, "cancel")
        }
    }

    private class FakeHistoryBackupsAccess : HistoryBackupsAccess {
        var settings = BackupSettingsFfi(enabled = false, thisDeviceWrites = false)
        var forgetGate: CompletableDeferred<Unit>? = null
        var begun = 0
        var turnedOff = 0

        override fun isCurrent(): Boolean = true

        override suspend fun settings(): BackupSettingsFfi = settings

        override suspend fun beginWords(): RecoveryWordsFfi {
            begun++
            return RecoveryWordsFfi(WORDS, listOf(2u, 7u))
        }

        override suspend fun confirmWords(answers: List<String>) = Unit

        override suspend fun forgetWords() {
            forgetGate?.await()
        }

        override suspend fun turnOff() {
            turnedOff++
            settings = BackupSettingsFfi(enabled = false, thisDeviceWrites = false)
        }

        override suspend fun beginRestore(words: String): BackupRestoreStatusFfi = idleRestoreStatus()

        override suspend fun cancelRestore(operation: String) = Unit

        override suspend fun restoreStatus(): BackupRestoreStatusFfi = idleRestoreStatus()

        override suspend fun followRestore(onStatus: (BackupRestoreStatusFfi, Boolean) -> Unit) = Unit
    }

    private class FakeLifecycleOwner(
        initialState: Lifecycle.State,
    ) : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply { currentState = initialState }

        override val lifecycle: Lifecycle get() = registry

        fun handleEvent(event: Lifecycle.Event) {
            registry.handleLifecycleEvent(event)
        }
    }

    private companion object {
        const val AUTH_FILE = "src/main/java/dev/ipf/whitenoise/android/ui/settings/HistoryBackupsActionAuth.kt"
        const val HISTORY_BACKUPS_SCREEN =
            "src/main/java/dev/ipf/whitenoise/android/ui/settings/HistoryBackupsScreen.kt"
        const val ACCOUNT_KEYS = "src/main/java/dev/ipf/whitenoise/android/ui/settings/AccountKeysScreen.kt"
        const val ACCOUNT_KEYS_DIALOGS = "src/main/java/dev/ipf/whitenoise/android/ui/settings/AccountKeysDialogs.kt"
        const val SIGN_IN = "src/main/java/dev/ipf/whitenoise/android/ui/onboarding/SignInScreen.kt"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        val WORDS =
            listOf(
                "alpha",
                "bravo",
                "charlie",
                "delta",
                "echo",
                "foxtrot",
                "golf",
                "hotel",
                "india",
                "juliet",
                "kilo",
                "lima",
            )

        fun encryptCipher(): Cipher {
            val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
            return Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
        }

        fun authResult(crypto: BiometricPrompt.CryptoObject?): BiometricPrompt.AuthenticationResult =
            BiometricPrompt.AuthenticationResult::class.java
                .getDeclaredConstructor(BiometricPrompt.CryptoObject::class.java, Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .newInstance(crypto, BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC)

        fun idleRestoreStatus(): BackupRestoreStatusFfi =
            BackupRestoreStatusFfi(
                operation = null,
                phase = BackupRestorePhaseFfi.IDLE,
                importedBundles = 0u,
                importedEvents = 0u,
                failedArchives = 0u,
                failedBundles = 0u,
                skippedBundles = 0u,
                revision = 0u,
            )
    }
}
