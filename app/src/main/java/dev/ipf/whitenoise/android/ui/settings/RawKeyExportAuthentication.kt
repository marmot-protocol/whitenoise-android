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
import dev.ipf.whitenoise.android.KeystoreAuthCryptoGate
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.encryptedBackupPassphraseInputsValid
import dev.ipf.whitenoise.android.state.APP_LOCK_ALLOWED_AUTHENTICATORS
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isAppLockCredentialAvailable
import dev.ipf.whitenoise.android.ui.common.COPIED_FEEDBACK_MILLIS
import dev.ipf.whitenoise.android.ui.common.rememberPasscodeChallengeHost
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
}

/** Cancels any outstanding challenge when the account owner or screen leaves composition. */
@Composable
internal fun rememberRawKeyExportAuthentication(
    owner: ProfileKeysUiState,
    appState: WhiteNoiseAppState,
): RawKeyExportAuthentication {
    val context = LocalContext.current
    val passcodeHost = rememberPasscodeChallengeHost(appState.appLock)
    val devicePrompt =
        remember(context, owner, appState) {
            RawKeyExportPrompt(context.findActivity()) {
                if (owner.rawExportDialog || owner.passwordDialog) {
                    owner.exportScreenLockRequired = true
                } else {
                    appState.present(R.string.toast_app_lock_screen_lock_required)
                }
            }
        }
    val authentication =
        remember(appState, passcodeHost, devicePrompt) {
            object : RawKeyExportAuthentication {
                override fun request(onAuthenticated: () -> Unit) {
                    if (appState.appLock.usesPasscodeCover) {
                        passcodeHost.request(
                            titleRes = R.string.raw_key_export_auth_title,
                            allowBiometricShortcut = true,
                            onVerified = onAuthenticated,
                        )
                    } else {
                        devicePrompt.request { if (!appState.appLock.usesPasscodeCover) onAuthenticated() }
                    }
                }

                override fun cancel() {
                    passcodeHost.cancel()
                    devicePrompt.cancel()
                }
            }
        }
    DisposableEffect(authentication) {
        onDispose { authentication.cancel() }
    }
    return authentication
}

/**
 * Mode-aware sensitive-action challenge titled [title]. In White Noise passcode mode this asks for the
 * White Noise passcode (with optional `BIOMETRIC_STRONG`-only shortcut when [allowBiometricShortcut] is true)
 * and never accepts the OS device PIN; otherwise it uses [rememberDeviceCredentialChallenge].
 */
@Composable
internal fun rememberAppLockSensitiveChallenge(
    appState: WhiteNoiseAppState,
    @StringRes title: Int,
    allowBiometricShortcut: Boolean = true,
    onUnavailable: () -> Unit,
): RawKeyExportAuthentication {
    val passcodeHost = rememberPasscodeChallengeHost(appState.appLock)
    val deviceChallenge = rememberDeviceCredentialChallenge(title, onUnavailable)
    return remember(appState, passcodeHost, deviceChallenge, title, allowBiometricShortcut) {
        object : RawKeyExportAuthentication {
            override fun request(onAuthenticated: () -> Unit) {
                if (appState.appLock.usesPasscodeCover) {
                    passcodeHost.request(
                        titleRes = title,
                        allowBiometricShortcut = allowBiometricShortcut,
                        onVerified = onAuthenticated,
                    )
                } else {
                    deviceChallenge.request { if (!appState.appLock.usesPasscodeCover) onAuthenticated() }
                }
            }

            override fun cancel() {
                passcodeHost.cancel()
                deviceChallenge.cancel()
            }
        }
    }
}

/**
 * The same one-shot device-credential challenge for another protected action, titled [title]. It is cancelled when
 * the caller leaves composition, and [onUnavailable] runs when no screen lock can be asked for.
 */
@Composable
internal fun rememberDeviceCredentialChallenge(
    @StringRes title: Int,
    onUnavailable: () -> Unit,
): RawKeyExportAuthentication {
    val context = LocalContext.current
    val latestOnUnavailable by rememberUpdatedState(onUnavailable)
    val challenge =
        remember(context, title) {
            RawKeyExportPrompt(context.findActivity(), title) { latestOnUnavailable() }
        }
    DisposableEffect(challenge) {
        onDispose { challenge.cancel() }
    }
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

/** Uses the framework prompt bound to an auth-per-use Keystore [BiometricPrompt.CryptoObject]. */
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
    private val onUnavailable: () -> Unit,
) : RawKeyExportAuthentication {
    private var activeRequest: CancellationSignal? = null

    /** Shows a fresh CryptoObject-bound credential challenge owned by one screen action. */
    override fun request(onAuthenticated: () -> Unit) {
        if (activeRequest != null) return
        val host = activity?.takeUnless { it.isFinishing || it.isDestroyed }
        if (host == null || !isCredentialAvailable(host)) {
            onUnavailable()
            return
        }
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
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        if (finish(request) && verifyRawKeyExportCipher(result.cryptoObject?.cipher, expectedCipher)) {
                            onAuthenticated()
                        }
                    }

                    override fun onAuthenticationError(
                        errorCode: Int,
                        errString: CharSequence,
                    ) {
                        finish(request)
                    }
                },
            )
        }.onFailure {
            if (finish(request)) request.cancel()
            onUnavailable()
        }
    }

    /** Retires the owner synchronously even when the framework callback is posted later. */
    override fun cancel() {
        activeRequest?.let { request ->
            if (finish(request)) request.cancel()
        }
    }

    /** Accepts only the first terminal event for this exact challenge. */
    private fun finish(request: CancellationSignal): Boolean {
        if (activeRequest !== request) return false
        activeRequest = null
        return true
    }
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
 * same screen can still deliver account secrets.
 */
internal fun RawKeyExportAuthentication.gateExport(
    ui: ProfileKeysUiState,
    canDeliverSecret: () -> Boolean,
    beginExport: (Boolean, KeyExportDestination) -> Unit,
): (Boolean, KeyExportDestination) -> Unit =
    { encrypted, destination ->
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

/** Reveal loading and expiry, copied-glyph reset, teardown cleanup, and hiding everything sensitive on stop. */
@Suppress("FunctionNaming")
@Composable
internal fun ProfileKeysEffects(
    ui: ProfileKeysUiState,
    lifecycle: Lifecycle,
    cancelAuthentication: () -> Unit,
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
                    ui.stopSensitiveOperations()
                    cancelAuthentication()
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
    var exportScreenLockRequired by mutableStateOf(false)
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
        exportScreenLockRequired = false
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
