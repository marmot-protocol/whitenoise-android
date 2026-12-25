package dev.ipf.whitenoise.android.ui.settings

import android.app.Activity
import android.hardware.biometrics.BiometricPrompt
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.Cipher
import javax.crypto.KeyGenerator

/**
 * The separate prompt for key export, history backups, erasing app data and the device authentication setting names
 * why an unlock did not go through, as device linking does (#6219).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KeyActionUnlockCoverageTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /**
     * No screen lock, a broken Keystore, cancel, lockout, timeout, an unavailable sensor, a failed key check and a
     * stop that finds the prompt still open each report their own message. None runs the action, and a cancel the app
     * makes reports nothing.
     */
    @Test
    fun aKeyActionPromptNamesEveryUnlockThatDoesNotGoThrough() {
        val harness = PromptHarness(Robolectric.buildActivity(Activity::class.java).create().get())
        harness.available = false
        harness.prompt.request { harness.runs++ }
        harness.available = true
        harness.brokenKeystore = true
        harness.prompt.request { harness.runs++ }
        harness.brokenKeystore = false
        listOf(
            BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED,
            BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT,
            BiometricPrompt.BIOMETRIC_ERROR_TIMEOUT,
            BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE,
        ).forEach { code ->
            harness.prompt.request { harness.runs++ }
            harness.callback.onAuthenticationError(code, "error")
        }
        harness.prompt.request { harness.runs++ }
        harness.deliverSuccess(BiometricPrompt.CryptoObject(encryptCipher()))
        harness.prompt.request { harness.runs++ }
        harness.prompt.interrupt()
        harness.deliverSuccess(harness.bound)
        harness.prompt.request { harness.runs++ }
        harness.prompt.cancel()

        assertEquals(
            listOf(
                R.string.toast_app_lock_screen_lock_required,
                R.string.app_lock_auth_unavailable,
                R.string.device_unlock_cancelled,
                R.string.app_lock_auth_locked,
                R.string.app_lock_auth_timed_out,
                R.string.app_lock_auth_unavailable,
                R.string.device_unlock_failed,
                R.string.device_unlock_interrupted,
            ),
            harness.failures,
        )
        assertEquals(0, harness.runs)
    }

    /** Stopping the screen during a History backups unlock reports the interruption once and runs nothing late. */
    @Test
    fun historyBackupsReportsAnUnlockInterruptedByAStop() {
        val harness = PromptHarness(Robolectric.buildActivity(Activity::class.java).create().get())
        val gate =
            HistoryBackupsActionGate(
                challengeFor = { harness.prompt },
                allChallenges = { listOf(harness.prompt) },
                canAuthorize = { true },
            )

        gate.authorize(HistoryBackupAuthAction.RevealWords) { harness.runs++ }
        gate.interrupt()
        harness.deliverSuccess(harness.bound)
        gate.interrupt()

        assertEquals(listOf(R.string.device_unlock_interrupted), harness.failures)
        assertEquals(0, harness.runs)
    }

    /** An unlock that fails while an export dialog is open is told in the dialog, and otherwise as the app's notice. */
    @Test
    fun aKeyUnlockFailureIsToldWhereTheUserIsLooking() {
        val presented = mutableListOf<Int>()
        val ui = ProfileKeysUiState()

        ui.reportUnlockFailure(R.string.device_unlock_cancelled) { presented += it }
        assertEquals(listOf(R.string.device_unlock_cancelled), presented)
        assertNull(ui.exportUnlockFailure)

        ui.openRawExport()
        ui.reportUnlockFailure(R.string.app_lock_auth_locked) { presented += it }
        assertEquals(listOf(R.string.device_unlock_cancelled), presented)
        assertEquals(R.string.app_lock_auth_locked, ui.exportUnlockFailure)
    }

    /**
     * Android ends the prompt as a cancel when Home is pressed, just before the screen stops, while an export dialog is
     * open. The stop closes that dialog, so the reason it showed is told as the app's notice instead, and the user
     * still sees it on return.
     */
    @Test
    fun anExportDialogsReasonOutlivesTheStopThatClosesIt() {
        val activity = composeRule.activity
        val appState =
            WhiteNoiseAppState(
                context = activity,
                draftStore = DraftStore.forContext(activity),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = "acct-a",
            )
        val ui = ProfileKeysUiState().apply { openRawExport() }
        val screen = composeRule.runOnUiThread { ScreenLifecycle() }
        composeRule.setContent {
            ProfileKeysEffects(ui, screen.lifecycle, {}, hasLocalKey = true, appState = appState)
        }

        composeRule.runOnIdle { ui.reportUnlockFailure(R.string.device_unlock_cancelled) { appState.present(it) } }
        composeRule.runOnIdle { screen.stop() }

        composeRule.runOnIdle {
            assertFalse(ui.rawExportDialog)
            assertEquals(AppText.Resource(R.string.device_unlock_cancelled), appState.toast?.title)
        }
    }

    /**
     * Asking again clears the export dialog's last reason, so a second failure with the same reason sets it anew and
     * TalkBack announces it again.
     */
    @Test
    fun askingAgainClearsTheExportDialogsLastReason() {
        val ui = ProfileKeysUiState().apply { openRawExport() }
        val reasonsWhenAsked = mutableListOf<Int?>()
        val authentication = RawKeyExportAuthentication { reasonsWhenAsked += ui.exportUnlockFailure }
        val export = authentication.gateExport(ui, canDeliverSecret = { true }) { _, _ -> }

        ui.reportUnlockFailure(R.string.device_unlock_cancelled) {}
        export(false, KeyExportDestination.File)
        ui.reportUnlockFailure(R.string.device_unlock_cancelled) {}

        assertEquals(listOf<Int?>(null), reasonsWhenAsked)
        assertEquals(R.string.device_unlock_cancelled, ui.exportUnlockFailure)
    }

    /** The open export dialog announces the unlock failure politely with its title. */
    @Test
    fun anExportDialogAnnouncesTheUnlockFailure() {
        val ui = ProfileKeysUiState().apply { openRawExport() }
        ui.exportUnlockFailure = R.string.device_unlock_interrupted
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
        val reason = composeRule.activity.getString(R.string.device_unlock_interrupted)
        composeRule
            .onNode(
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite) and
                    SemanticsMatcher("describes \"$reason\"") { node ->
                        node.config
                            .getOrElseNullable(SemanticsProperties.ContentDescription) { null }
                            ?.any { reason in it } == true
                    },
                useUnmergedTree = true,
            ).assertIsDisplayed()
    }

    /** A [RawKeyExportPrompt] whose framework prompt the test ends, recording each reported failure. */
    private class PromptHarness(
        activity: Activity,
    ) {
        var available = true
        var brokenKeystore = false
        var runs = 0
        val failures = mutableListOf<Int>()
        lateinit var bound: BiometricPrompt.CryptoObject
        lateinit var callback: BiometricPrompt.AuthenticationCallback
        val prompt =
            RawKeyExportPrompt(
                activity = activity,
                isCredentialAvailable = { available },
                createCipher = { if (brokenKeystore) error("keystore unavailable") else encryptCipher() },
                authenticate = { _, _, crypto, _, cb ->
                    bound = crypto
                    callback = cb
                },
                onFailed = { failures += it },
            )

        /** Ends the last prompt as a success that carries [crypto]. */
        fun deliverSuccess(crypto: BiometricPrompt.CryptoObject) {
            callback.onAuthenticationSucceeded(
                BiometricPrompt.AuthenticationResult::class.java
                    .getDeclaredConstructor(BiometricPrompt.CryptoObject::class.java, Int::class.javaPrimitiveType)
                    .apply { isAccessible = true }
                    .newInstance(crypto, BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL),
            )
        }
    }

    /** A screen lifecycle the test stops without destroying the composition. */
    private class ScreenLifecycle : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry

        /** Delivers ON_PAUSE and ON_STOP, as pressing Home does. */
        fun stop() {
            registry.currentState = Lifecycle.State.CREATED
        }
    }

    private companion object {
        /** A fresh initialized cipher, standing in for the Keystore one the prompt binds. */
        fun encryptCipher(): Cipher {
            val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
            return Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        }
    }
}
