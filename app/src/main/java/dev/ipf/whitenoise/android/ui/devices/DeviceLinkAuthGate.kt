@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import android.app.Activity
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.KeystoreAuthCryptoGate
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.APP_LOCK_ALLOWED_AUTHENTICATORS
import dev.ipf.whitenoise.android.state.DeviceLinkController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isAppLockCredentialAvailable
import dev.ipf.whitenoise.android.state.start
import dev.ipf.whitenoise.android.ui.findActivity
import dev.ipf.whitenoise.android.verifyExpectedAuthCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.crypto.Cipher

/**
 * How one device-linking unlock ended. Only [Verified] and [NoCredentialConfigured] allow the action. Every other
 * outcome carries the [failureMessage] that tells the user why nothing happened and what to do next (#6219).
 */
internal enum class CredentialOutcome(
    @param:StringRes val failureMessage: Int?,
) {
    Verified(null),
    NoCredentialConfigured(null),
    Cancelled(R.string.device_unlock_cancelled),
    LockedOut(R.string.app_lock_auth_locked),
    TimedOut(R.string.app_lock_auth_timed_out),
    Unavailable(R.string.app_lock_auth_unavailable),

    /** The prompt reported success but the Keystore key check failed, or it ended with an unexpected error. */
    Failed(R.string.device_unlock_failed),

    /** The screen stopped or the system cancelled the prompt, or a success arrived after its request changed. */
    Interrupted(R.string.device_unlock_interrupted),
    ;

    /** True when the user authenticated or when no screen lock / biometric is configured on this device. */
    val allowsAction: Boolean
        get() = this == Verified || this == NoCredentialConfigured
}

private const val UNLOCK_LOG_TAG = "DeviceUnlock"

/**
 * Logs an unlock that did not allow its action, with the [outcome] and the framework's [errorCode] only, so a
 * diagnostics upload can name the reason without any account or device detail.
 */
internal fun logUnlockNotVerified(
    outcome: CredentialOutcome,
    errorCode: Int? = null,
) {
    Log.w(UNLOCK_LOG_TAG, "unlock_not_verified outcome=${outcome.name} code=${errorCode ?: "none"}")
}

private val DEVICE_LINK_CONSENT_CHALLENGE = "white-noise-device-link-consent".toByteArray(Charsets.UTF_8)

private val deviceLinkConsentCryptoGate by lazy {
    KeystoreAuthCryptoGate(
        keyAlias = "white_noise_device_link_consent_v2",
        authTypes = KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
        challenge = DEVICE_LINK_CONSENT_CHALLENGE,
    )
}

/**
 * Verifies strong biometric or device-credential authentication and that [actualCipher] is the exact authenticated
 * [expectedCipher].
 */
internal fun verifyDeviceLinkConsentResult(
    authenticationType: Int,
    actualCipher: Cipher?,
    expectedCipher: Cipher?,
): Boolean {
    val allowedType =
        authenticationType == BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC ||
            authenticationType == BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL
    return allowedType && verifyExpectedAuthCipher(actualCipher, expectedCipher, DEVICE_LINK_CONSENT_CHALLENGE)
}

/** Reports whether this device has either strong biometrics or a screen lock PIN, pattern or password configured. */
internal fun isDeviceLinkCredentialAvailable(host: Activity): Boolean = isAppLockCredentialAvailable(host)

/** A CryptoObject-bound biometric-or-PIN system challenge scoped to one device-linking or management action. */
internal class DeviceLinkCredentialPrompt(
    private val activity: Activity?,
    private val isDeviceSecure: (Activity) -> Boolean = ::isDeviceLinkCredentialAvailable,
    private val createCipher: () -> Cipher = deviceLinkConsentCryptoGate::createCipher,
    private val authenticate: (
        Activity,
        BiometricPrompt.CryptoObject,
        CancellationSignal,
        BiometricPrompt.AuthenticationCallback,
    ) -> Unit = { host, crypto, session, callback ->
        authenticateDeviceLinkPrompt(host, R.string.link_consent_unlock, crypto, session, callback)
    },
) {
    private var active: CancellationSignal? = null
    private var pending: ((CredentialOutcome) -> Unit)? = null

    /**
     * Launches a fresh CryptoObject-bound prompt when a screen lock or strong biometric is enrolled, or returns
     * [CredentialOutcome.NoCredentialConfigured] immediately when none is configured. A host that is already
     * finishing returns [CredentialOutcome.Interrupted].
     */
    fun request(onResult: (CredentialOutcome) -> Unit) {
        if (active != null) return
        val host = activity?.takeUnless { it.isFinishing || it.isDestroyed }
        when {
            host == null -> {
                logUnlockNotVerified(CredentialOutcome.Interrupted)
                onResult(CredentialOutcome.Interrupted)
            }
            !isDeviceSecure(host) -> onResult(CredentialOutcome.NoCredentialConfigured)
            else -> launchPrompt(host, onResult)
        }
    }

    /** Allocates a fresh cipher and launches [authenticate] for [host]. */
    private fun launchPrompt(
        host: Activity,
        onResult: (CredentialOutcome) -> Unit,
    ) {
        val session = CancellationSignal()
        active = session
        pending = onResult
        runCatching {
            val expectedCipher = createCipher()
            authenticate(
                host,
                BiometricPrompt.CryptoObject(expectedCipher),
                session,
                callbackFor(session, expectedCipher),
            )
        }.onFailure { finish(session, CredentialOutcome.Unavailable) }
    }

    /** Cancels any active prompt and retires its callback synchronously, reporting nothing. */
    fun cancel() {
        val session = active
        active = null
        pending = null
        session?.cancel()
    }

    /** Cancels an active prompt because its screen stopped, reporting [CredentialOutcome.Interrupted] to its caller. */
    fun interrupt() {
        val session = active ?: return
        finish(session, CredentialOutcome.Interrupted)
        session.cancel()
    }

    /** Bridges framework biometric callbacks to [verifyDeviceLinkConsentResult] for this exact [session]. */
    private fun callbackFor(
        session: CancellationSignal,
        expectedCipher: Cipher,
    ) = object : BiometricPrompt.AuthenticationCallback() {
        /** Reports success only when the result carries the exact cipher this prompt bound, and a failure otherwise. */
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
            val verified =
                verifyDeviceLinkConsentResult(
                    result.authenticationType,
                    result.cryptoObject?.cipher,
                    expectedCipher,
                )
            finish(session, if (verified) CredentialOutcome.Verified else CredentialOutcome.Failed)
        }

        /** Reports why the framework ended the prompt. */
        override fun onAuthenticationError(
            errorCode: Int,
            errString: CharSequence,
        ) {
            finish(session, credentialPromptErrorOutcome(errorCode), errorCode)
        }
    }

    /**
     * Delivers only the first terminal outcome for [session], logging one that does not allow the action with the
     * framework's [errorCode] and nothing about the account or device.
     */
    private fun finish(
        session: CancellationSignal,
        outcome: CredentialOutcome,
        errorCode: Int? = null,
    ) {
        if (active !== session) return
        val onResult = pending
        active = null
        pending = null
        if (!outcome.allowsAction) {
            logUnlockNotVerified(outcome, errorCode)
        }
        onResult?.invoke(outcome)
    }
}

/**
 * Names why the framework prompt ended with [errorCode]. Every outcome fails closed:
 * [CredentialOutcome.NoCredentialConfigured] is only reachable from the pre-prompt `!isDeviceSecure(host)` check, so a
 * prompt error can never bypass the bound cipher. A system cancel, as when another operation takes the sensor, is an
 * interruption rather than the user's choice. Android ends the prompt on Home and when the screen turns off with the
 * same user-cancel code as the Cancel button, so those read as cancelled.
 */
internal fun credentialPromptErrorOutcome(errorCode: Int): CredentialOutcome =
    when (errorCode) {
        BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED -> CredentialOutcome.Cancelled
        BiometricPrompt.BIOMETRIC_ERROR_CANCELED -> CredentialOutcome.Interrupted
        BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT,
        BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT_PERMANENT,
        -> CredentialOutcome.LockedOut
        BiometricPrompt.BIOMETRIC_ERROR_TIMEOUT -> CredentialOutcome.TimedOut
        BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE,
        BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT,
        BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS,
        BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL,
        -> CredentialOutcome.Unavailable
        else -> CredentialOutcome.Failed
    }

/**
 * Launches the framework [BiometricPrompt] bound to [cryptoObject] accepting strong biometrics or device credential
 * for a device-linking or linked-device management action.
 */
internal fun authenticateDeviceLinkPrompt(
    host: Activity,
    @StringRes title: Int,
    cryptoObject: BiometricPrompt.CryptoObject,
    session: CancellationSignal,
    callback: BiometricPrompt.AuthenticationCallback,
) {
    BiometricPrompt
        .Builder(host)
        .setTitle(host.getString(title))
        .setAllowedAuthenticators(APP_LOCK_ALLOWED_AUTHENTICATORS)
        .build()
        .authenticate(cryptoObject, session, host.mainExecutor, callback)
}

/** One-shot CryptoObject-bound biometric-or-PIN gate for a high-privilege device-linking or management action. */
internal fun interface DeviceLinkActionAuth {
    /**
     * Requests fresh authentication titled [title] when a screen lock or strong biometric is enrolled, running
     * [onVerified] on verified success (or directly when no screen lock is configured).
     */
    fun authorize(
        @StringRes title: Int,
        onVerified: () -> Unit,
    )

    /** Cancels any pending challenge so a stale callback cannot run. */
    fun cancel() = Unit
}

/**
 * Coordinates one active [DeviceLinkCredentialPrompt] across a screen's protected device-linking actions. Cancels
 * pending challenges cleanly, drops late callbacks once [canCommit] turns false, and passes every unlock that does
 * not go through to [onFailed], including one still open when the screen stops, which it [interrupt]s.
 */
internal class DeviceLinkActionGate(
    private val createPrompt: (Int) -> DeviceLinkCredentialPrompt,
    private val canCommit: () -> Boolean,
    private val onFailed: (CredentialOutcome) -> Unit,
) : DeviceLinkActionAuth {
    private var active: DeviceLinkCredentialPrompt? = null

    override fun authorize(
        @StringRes title: Int,
        onVerified: () -> Unit,
    ) {
        if (active != null || !canCommit()) return
        val prompt = createPrompt(title)
        active = prompt
        prompt.request { outcome ->
            if (active !== prompt) return@request
            active = null
            when {
                !canCommit() -> Unit
                outcome.allowsAction -> onVerified()
                else -> onFailed(outcome)
            }
        }
    }

    override fun cancel() {
        val prompt = active
        active = null
        prompt?.cancel()
    }

    /** Ends a pending prompt because the screen stopped, so the user is told why when they return. */
    fun interrupt() {
        val prompt = active ?: return
        active = null
        prompt.cancel()
        logUnlockNotVerified(CredentialOutcome.Interrupted)
        onFailed(CredentialOutcome.Interrupted)
    }
}

/**
 * Remembers a CryptoObject-bound biometric-or-PIN gate scoped to [ownerKey]. A pending challenge is interrupted on
 * [Lifecycle.Event.ON_STOP], which [onFailed] reports, and cancelled silently on disposal. Late results are ignored
 * once [stillCurrent] is false or the host is no longer started.
 */
@Composable
internal fun rememberDeviceLinkActionAuth(
    ownerKey: Any?,
    stillCurrent: () -> Boolean,
    onFailed: (CredentialOutcome) -> Unit,
): DeviceLinkActionAuth {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestStillCurrent by rememberUpdatedState(stillCurrent)
    val latestOnFailed by rememberUpdatedState(onFailed)
    val activity = context.findActivity()
    val gate =
        remember(activity, ownerKey) {
            DeviceLinkActionGate(
                createPrompt = { title ->
                    DeviceLinkCredentialPrompt(
                        activity = activity,
                        authenticate = { host, crypto, session, callback ->
                            authenticateDeviceLinkPrompt(host, title, crypto, session, callback)
                        },
                    )
                },
                canCommit = { lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && latestStillCurrent() },
                onFailed = { latestOnFailed(it) },
            )
        }
    DisposableEffect(gate) { onDispose(gate::cancel) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { gate.interrupt() }
    return gate
}

/**
 * Remembers the active account's device-linking auth gate for Settings -> Devices. An unlock that does not go through
 * is reported to [onFailed], which by default shows its reason as the app's notice.
 */
@Composable
internal fun rememberLinkedDevicesAuth(
    appState: WhiteNoiseAppState,
    controller: DeviceLinkController,
    key: Pair<String, Int>,
    onFailed: (CredentialOutcome) -> Unit = { outcome -> outcome.failureMessage?.let { appState.present(it) } },
): DeviceLinkActionAuth =
    rememberDeviceLinkActionAuth(
        ownerKey = key,
        stillCurrent = {
            appState.activeAccountRef == controller.accountRef && appState.runtimeGeneration == key.second
        },
        onFailed = onFailed,
    )

/** Gates starting a fresh link or move behind biometric-or-PIN verification when a screen lock is set. */
internal fun authorizeDeviceLinkStart(
    scope: CoroutineScope,
    controller: DeviceLinkController,
    auth: DeviceLinkActionAuth,
    onOpened: () -> Unit = {},
) {
    val moving = controller.roster.roster?.hasOtherDevices == true
    val title = if (moving) R.string.device_move_auth_title else R.string.link_device_auth_title
    auth.authorize(title) {
        onOpened()
        if (!controller.link?.newDevice.inProgress()) scope.launch { controller.start() }
    }
}
