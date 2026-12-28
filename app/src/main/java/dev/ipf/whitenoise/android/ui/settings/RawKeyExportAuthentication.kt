package dev.ipf.whitenoise.android.ui.settings

import android.app.Activity
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.security.keystore.KeyProperties
import androidx.annotation.StringRes
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.ipf.whitenoise.android.KeystoreAuthCryptoGate
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.encryptedBackupPassphraseInputsValid
import dev.ipf.whitenoise.android.state.APP_LOCK_ALLOWED_AUTHENTICATORS
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isAppLockCredentialAvailable
import dev.ipf.whitenoise.android.ui.common.COPIED_FEEDBACK_MILLIS
import dev.ipf.whitenoise.android.ui.devices.CredentialOutcome
import dev.ipf.whitenoise.android.ui.devices.credentialPromptErrorOutcome
import dev.ipf.whitenoise.android.ui.devices.logUnlockNotVerified
import dev.ipf.whitenoise.android.ui.findActivity
import dev.ipf.whitenoise.android.verifyExpectedAuthCipher
import kotlinx.coroutines.delay
import javax.crypto.Cipher

/** A fresh, one-shot challenge for any private-key action: reveal, copy, raw export or encrypted export. */
internal fun interface RawKeyExportAuthentication {
    /** Runs the action after Android accepts the current credential challenge. */
    fun request(onAuthenticated: () -> Unit)

    /** Invalidates the result before dismissing a pending challenge. */
    fun cancel() = Unit

    /** Ends a pending challenge because its screen stopped, so the user is told why when they return. */
    fun interrupt() = cancel()
}

/**
 * Cancels any outstanding challenge when the account owner or screen leaves composition. An unlock that does not go
 * through is told in the open export dialog, or as the app's notice.
 */
@Composable
internal fun rememberRawKeyExportAuthentication(
    owner: ProfileKeysUiState,
    appState: WhiteNoiseAppState,
): RawKeyExportAuthentication {
    val context = LocalContext.current
    val authentication =
        remember(context, owner, appState) {
            RawKeyExportPrompt(context.findActivity()) { message ->
                owner.reportUnlockFailure(message) { appState.present(it) }
            }
        }
    DisposableEffect(authentication) {
        onDispose { authentication.cancel() }
    }
    return authentication
}

/**
 * The same one-shot device-credential challenge for another protected action, titled [title]. It is interrupted when
 * the screen stops while it is still open, and cancelled when the caller leaves composition. [onFailed] gets the
 * reason for every unlock that does not go through, including one interrupted by a stop and a missing screen lock.
 */
@Composable
internal fun rememberDeviceCredentialChallenge(
    @StringRes title: Int,
    onFailed: (Int) -> Unit,
): RawKeyExportAuthentication {
    val context = LocalContext.current
    val latestOnFailed by rememberUpdatedState(onFailed)
    val challenge =
        remember(context, title) {
            RawKeyExportPrompt(context.findActivity(), title) { latestOnFailed(it) }
        }
    DisposableEffect(challenge) {
        onDispose { challenge.cancel() }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { challenge.interrupt() }
    return challenge
}

private val RAW_KEY_EXPORT_CHALLENGE = "white-noise-raw-key-export".toByteArray(Charsets.UTF_8)

private val rawKeyExportCryptoGate by lazy {
    KeystoreAuthCryptoGate(
        keyAlias = "white_noise_raw_key_export_v1",
        authTypes = KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
        challenge = RAW_KEY_EXPORT_CHALLENGE,
    )
}

/** Verifies that [actualCipher] is the exact authenticated [expectedCipher] bound to a raw-key challenge. */
internal fun verifyRawKeyExportCipher(
    actualCipher: Cipher?,
    expectedCipher: Cipher?,
): Boolean = verifyExpectedAuthCipher(actualCipher, expectedCipher, RAW_KEY_EXPORT_CHALLENGE)

/**
 * Uses the framework prompt bound to an auth-per-use Keystore [BiometricPrompt.CryptoObject]. Every unlock that does
 * not go through reports its reason to [onFailed]: a missing screen lock, a Keystore or key check failure, the
 * framework's error, or an interruption when the screen stops with the prompt still open (#6219).
 */
internal class RawKeyExportPrompt(
    private val activity: Activity?,
    @StringRes private val title: Int = R.string.raw_key_export_auth_title,
    private val isCredentialAvailable: (Activity) -> Boolean = ::isAppLockCredentialAvailable,
    private val createCipher: () -> Cipher = rawKeyExportCryptoGate::createCipher,
    private val authenticate: (
        Activity,
        Int,
        BiometricPrompt.CryptoObject,
        CancellationSignal,
        BiometricPrompt.AuthenticationCallback,
    ) -> Unit = ::authenticateRawKeyExportPrompt,
    private val onFailed: (Int) -> Unit,
) : RawKeyExportAuthentication {
    private var activeRequest: CancellationSignal? = null

    /** Shows a fresh CryptoObject-bound credential challenge owned by one screen action. */
    override fun request(onAuthenticated: () -> Unit) {
        if (activeRequest != null) return
        val host = activity?.takeUnless { it.isFinishing || it.isDestroyed }
        when {
            host == null -> fail(CredentialOutcome.Interrupted)
            !isCredentialAvailable(host) -> fail(CredentialOutcome.NoCredentialConfigured)
            else -> launch(host, onAuthenticated)
        }
    }

    /** Binds a fresh cipher and shows the framework prompt on [host]. */
    private fun launch(
        host: Activity,
        onAuthenticated: () -> Unit,
    ) {
        val request = CancellationSignal()
        activeRequest = request
        runCatching {
            val expectedCipher = createCipher()
            authenticate(
                host,
                title,
                BiometricPrompt.CryptoObject(expectedCipher),
                request,
                object : BiometricPrompt.AuthenticationCallback() {
                    /** Runs the action only for the exact bound cipher, and reports a failed key check otherwise. */
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        if (!finish(request)) return
                        if (verifyRawKeyExportCipher(result.cryptoObject?.cipher, expectedCipher)) {
                            onAuthenticated()
                        } else {
                            fail(CredentialOutcome.Failed)
                        }
                    }

                    /** Reports why the framework ended the prompt. */
                    override fun onAuthenticationError(
                        errorCode: Int,
                        errString: CharSequence,
                    ) {
                        if (finish(request)) fail(credentialPromptErrorOutcome(errorCode), errorCode)
                    }
                },
            )
        }.onFailure {
            if (finish(request)) {
                request.cancel()
                fail(CredentialOutcome.Unavailable)
            }
        }
    }

    /** Retires the owner synchronously even when the framework callback is posted later. */
    override fun cancel() {
        activeRequest?.let { request ->
            if (finish(request)) request.cancel()
        }
    }

    /** Retires a pending challenge because its screen stopped, and reports the interruption. */
    override fun interrupt() {
        val request = activeRequest ?: return
        if (finish(request)) {
            request.cancel()
            fail(CredentialOutcome.Interrupted)
        }
    }

    /**
     * Reports [outcome]'s reason, logging it with the framework's [errorCode] and nothing about the account. A missing
     * screen lock is logged too, with no code, so a diagnostics upload shows that refusal as well.
     */
    private fun fail(
        outcome: CredentialOutcome,
        errorCode: Int? = null,
    ) {
        logUnlockNotVerified(outcome, errorCode)
        onFailed(outcome.keyActionFailureMessage)
    }

    /** Accepts only the first terminal event for this exact challenge. */
    private fun finish(request: CancellationSignal): Boolean {
        if (activeRequest !== request) return false
        activeRequest = null
        return true
    }
}

/**
 * The message for a key or settings unlock that ended this way. Device linking lets an action through when no screen
 * lock is set, but these actions refuse it and ask for one.
 */
private val CredentialOutcome.keyActionFailureMessage: Int
    get() =
        if (this == CredentialOutcome.NoCredentialConfigured) {
            R.string.toast_app_lock_screen_lock_required
        } else {
            failureMessage ?: R.string.device_unlock_failed
        }

/** Launches the framework [BiometricPrompt] bound to [cryptoObject] for a raw-key or destructive-action challenge. */
private fun authenticateRawKeyExportPrompt(
    host: Activity,
    @StringRes title: Int,
    cryptoObject: BiometricPrompt.CryptoObject,
    request: CancellationSignal,
    callback: BiometricPrompt.AuthenticationCallback,
) {
    BiometricPrompt
        .Builder(host)
        .setTitle(host.getString(title))
        .setAllowedAuthenticators(APP_LOCK_ALLOWED_AUTHENTICATORS)
        .build()
        .authenticate(cryptoObject, request, host.mainExecutor, callback)
}

/** Gives each presentation its own consent, so reopening cannot accept a retired callback. */
internal fun ProfileKeysUiState.openRawExport() {
    rawKeyConsent = Any()
    rawExportDialog = true
}

/** Encrypted export gets the same per-presentation consent as raw export. */
internal fun ProfileKeysUiState.openEncryptedExport() {
    rawKeyConsent = Any()
    passwordDialog = true
}

/**
 * Every export, raw or encrypted, waits for a fresh challenge and starts preparation only while its own dialog and the
 * same screen can still deliver account secrets. Asking again clears the dialog's last unlock failure, so a repeated
 * reason is set anew and announced again.
 */
internal fun RawKeyExportAuthentication.gateExport(
    ui: ProfileKeysUiState,
    canDeliverSecret: () -> Boolean,
    beginExport: (Boolean, KeyExportDestination) -> Unit,
): (Boolean, KeyExportDestination) -> Unit =
    { encrypted, destination ->
        ui.exportUnlockFailure = null
        val dialogReady = {
            if (encrypted) {
                ui.passwordDialog &&
                    encryptedBackupPassphraseInputsValid(ui.password.text.toString(), ui.confirmation.text.toString())
            } else {
                ui.rawExportDialog
            }
        }
        authorize(ui, { dialogReady() && ui.exportIdle && canDeliverSecret() }) {
            beginExport(encrypted, destination)
        }
    }

/** Applies the same one-shot ownership check before every private-key disclosure. */
internal fun RawKeyExportAuthentication.authorize(
    ui: ProfileKeysUiState,
    canDeliver: () -> Boolean,
    onAuthenticated: () -> Unit,
) {
    if (canDeliver()) {
        val consent = ui.rawKeyConsent
        request {
            if (ui.rawKeyConsent === consent && canDeliver()) onAuthenticated()
        }
    }
}

/**
 * Reveal loading and expiry, copied-glyph reset, teardown cleanup, and hiding everything sensitive on stop. A
 * pending unlock is interrupted on stop, after the dialogs close, so its reason shows as the app's notice. A reason an
 * open export dialog already shows, such as the cancel Android reports when Home ends the prompt before the stop,
 * moves to the app's notice as the dialog closes.
 */
@Composable
internal fun ProfileKeysEffects(
    ui: ProfileKeysUiState,
    lifecycle: Lifecycle,
    interruptAuthentication: () -> Unit,
    hasLocalKey: Boolean,
    appState: WhiteNoiseAppState,
) {
    LaunchedEffect(ui.privateKey) {
        if (ui.privateKey != null) {
            delay(PRIVATE_KEY_EXPIRY_MILLIS)
            ui.hidePrivateKey()
        }
    }
    LaunchedEffect(ui.encryptedBackup) {
        val backup = ui.encryptedBackup ?: return@LaunchedEffect
        delay(backup.remainingMillis())
        if (ui.encryptedBackup === backup) ui.encryptedBackup = null
    }
    LaunchedEffect(ui.copiedKey) {
        if (ui.copiedKey != null) {
            delay(COPIED_FEEDBACK_MILLIS)
            ui.copiedKey = null
        }
    }
    LaunchedEffect(hasLocalKey, appState.signOutInProgress, appState.wipeInProgress) {
        if (!hasLocalKey || appState.signOutInProgress || appState.wipeInProgress) {
            ui.stopSensitiveOperations()
        }
    }
    DisposableEffect(lifecycle, ui) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) {
                    val reason = ui.exportUnlockFailure
                    ui.stopSensitiveOperations()
                    reason?.let { appState.present(it) }
                    interruptAuthentication()
                }
            }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            ui.stopSensitiveOperations()
        }
    }
}

/** The key the copy glyph last acknowledged; it shows a check for two seconds. */
internal enum class CopiedProfileKey { Public, Private, Encrypted }

/** Explicit user-selected delivery of an account-bound native export. */
internal enum class KeyExportDestination { File, Preview, Share }

/** Transient screen state; everything sensitive clears on stop and on dispose. */
internal class ProfileKeysUiState(
    private val fileExport: KeyFileExport = KeyFileExport(),
) {
    var privateKey by mutableStateOf<String?>(null)
    var revealRequested by mutableStateOf(false)
    var copiedKey by mutableStateOf<CopiedProfileKey?>(null)
    var encryptedBackup by mutableStateOf<PendingKeyExport?>(null)
    var shareErrorDialog by mutableStateOf(false)
    var nativeExportError by mutableStateOf<Int?>(null)
    var passwordDialog by mutableStateOf(false)
    var rawExportDialog by mutableStateOf(false)
    var rawKeyConsent = Any()
    var exportBusy by mutableStateOf(false)
    var exportUnlockFailure by mutableStateOf<Int?>(null)
    var wipeSheet by mutableStateOf(false)
    var wipeConfirm by mutableStateOf(false)
    var wipeConfirmInput by mutableStateOf(TextFieldState())
    val exportOperation = ProfileKeyOperation()
    val copyOperation = ProfileKeyOperation()
    val revealOperation = ProfileKeyOperation()
    val password = TextFieldState()
    val confirmation = TextFieldState()

    /** Hides the revealed key. */
    fun hidePrivateKey() {
        revealOperation.cancel()
        revealRequested = false
        privateKey = null
    }

    /** Invalidates native work immediately while the inert confirmation finishes its exit. */
    fun cancelExportPreparation() {
        rawKeyConsent = Any()
        exportOperation.cancel()
        exportBusy = false
        exportUnlockFailure = null
        clearPasswords()
    }

    /** Removes the confirmation after exit, or immediately when its sensitive owner is lost. */
    fun cancelExport() {
        cancelExportPreparation()
        rawExportDialog = false
        passwordDialog = false
        encryptedBackup = null
    }

    /** True when no export is being prepared, picked or written. */
    val exportIdle: Boolean
        get() = !exportBusy && fileExport.idle

    /**
     * Prevents delayed export preparation, clipboard writes and reveals after backgrounding or leaving
     * this account.
     */
    fun stopSensitiveOperations() {
        cancelExport()
        copyOperation.cancel()
        hidePrivateKey()
        copiedKey = null
    }

    /** Tells why an unlock failed in the open export dialog, or through [present] when no dialog is open. */
    fun reportUnlockFailure(
        @StringRes message: Int,
        present: (Int) -> Unit,
    ) {
        if (rawExportDialog || passwordDialog) exportUnlockFailure = message else present(message)
    }

    /** Clears both export password fields. */
    fun clearPasswords() {
        password.edit { replace(0, length, "") }
        confirmation.edit { replace(0, length, "") }
    }

    /** Closes the export dialogs and hides the key; used before handing off to the file picker and on stop. */
    fun hideSensitive() {
        hidePrivateKey()
        rawExportDialog = false
        passwordDialog = false
        encryptedBackup = null
        clearPasswords()
    }
}
