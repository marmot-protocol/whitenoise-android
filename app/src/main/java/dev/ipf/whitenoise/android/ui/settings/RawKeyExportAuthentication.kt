package dev.ipf.whitenoise.android.ui.settings

import android.app.Activity
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import dev.ipf.whitenoise.android.AuthenticatedCipherGate
import dev.ipf.whitenoise.android.CipherBoundAuthenticationCallback
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.authenticateWithCipher
import dev.ipf.whitenoise.android.core.encryptedBackupPassphraseInputsValid
import dev.ipf.whitenoise.android.state.APP_LOCK_ALLOWED_AUTHENTICATORS
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isAppLockCredentialAvailable
import dev.ipf.whitenoise.android.ui.findActivity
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
    val authentication =
        remember(context, owner, appState) {
            RawKeyExportPrompt(context.findActivity()) {
                if (owner.rawExportDialog || owner.passwordDialog) {
                    owner.exportScreenLockRequired = true
                } else {
                    appState.present(R.string.toast_app_lock_screen_lock_required)
                }
            }
        }
    DisposableEffect(authentication) {
        onDispose { authentication.cancel() }
    }
    return authentication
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

/** Protected actions are released only by a cipher this per-use Keystore key authenticated for that one prompt. */
private val PROTECTED_ACTION_CIPHER_GATE = AuthenticatedCipherGate("white_noise_protected_action_v1")

/** Uses the framework prompt so profile-key callbacks are independent of App Lock's AndroidX host. */
private class RawKeyExportPrompt(
    private val activity: Activity?,
    @StringRes private val title: Int = R.string.raw_key_export_auth_title,
    private val onUnavailable: () -> Unit,
) : RawKeyExportAuthentication {
    private var activeRequest: CancellationSignal? = null

    /** Shows a fresh credential challenge owned by one screen action. */
    override fun request(onAuthenticated: () -> Unit) {
        if (activeRequest != null) return
        val host = activity?.takeUnless { it.isFinishing || it.isDestroyed }
        if (host == null || !isAppLockCredentialAvailable(host)) {
            onUnavailable()
            return
        }
        val request = CancellationSignal()
        activeRequest = request
        runCatching {
            BiometricPrompt
                .Builder(host)
                .setTitle(host.getString(title))
                .setAllowedAuthenticators(APP_LOCK_ALLOWED_AUTHENTICATORS)
                .build()
                .authenticateWithCipher(
                    createCipher = PROTECTED_ACTION_CIPHER_GATE::createCipher,
                    cancellation = request,
                    executor = host.mainExecutor,
                ) { expectedCipher ->
                    protectedActionCallback(
                        expectedCipher = expectedCipher,
                        finish = { finish(request) },
                        onAuthenticated = onAuthenticated,
                    )
                }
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

/**
 * The prompt callback for a protected action. [onAuthenticated] runs only when the result carries [expectedCipher],
 * that cipher completes, and [finish] confirms the challenge is still the current one. A forged or mismatched success
 * and every error only retire the challenge.
 */
internal fun protectedActionCallback(
    expectedCipher: Cipher,
    finish: () -> Boolean,
    onAuthenticated: () -> Unit,
): CipherBoundAuthenticationCallback =
    CipherBoundAuthenticationCallback(
        expectedCipher = expectedCipher,
        onVerified = { if (finish()) onAuthenticated() },
        onRejected = { finish() },
        onError = { finish() },
    )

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
