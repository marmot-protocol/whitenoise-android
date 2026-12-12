@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import android.app.Activity
import android.app.KeyguardManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.security.keystore.KeyProperties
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
import dev.ipf.whitenoise.android.state.isAppLockCredentialAvailable
import dev.ipf.whitenoise.android.ui.findActivity
import dev.ipf.whitenoise.android.verifyExpectedAuthCipher
import javax.crypto.Cipher

internal enum class CredentialOutcome {
    Verified,
    Cancelled,
    Unavailable,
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
internal fun isDeviceLinkCredentialAvailable(host: Activity): Boolean =
    isAppLockCredentialAvailable(host) ||
        host.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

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

    fun request(onResult: (CredentialOutcome) -> Unit) {
        if (active != null) return
        val host = activity?.takeUnless { it.isFinishing || it.isDestroyed }
        if (host == null || !isDeviceSecure(host)) {
            onResult(CredentialOutcome.Unavailable)
            return
        }
        val session = CancellationSignal()
        active = session
        runCatching {
            val expectedCipher = createCipher()
            authenticate(
                host,
                BiometricPrompt.CryptoObject(expectedCipher),
                session,
                callbackFor(session, expectedCipher, onResult),
            )
        }.onFailure { finish(session, CredentialOutcome.Unavailable, onResult) }
    }

    fun cancel() {
        val session = active
        active = null
        session?.cancel()
    }

    private fun callbackFor(
        session: CancellationSignal,
        expectedCipher: Cipher,
        onResult: (CredentialOutcome) -> Unit,
    ) = object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
            val verified =
                verifyDeviceLinkConsentResult(
                    result.authenticationType,
                    result.cryptoObject?.cipher,
                    expectedCipher,
                )
            finish(session, if (verified) CredentialOutcome.Verified else CredentialOutcome.Cancelled, onResult)
        }

        override fun onAuthenticationError(
            errorCode: Int,
            errString: CharSequence,
        ) {
            finish(session, deviceLinkAuthErrorOutcome(errorCode), onResult)
        }
    }

    private fun finish(
        session: CancellationSignal,
        outcome: CredentialOutcome,
        onResult: (CredentialOutcome) -> Unit,
    ) {
        if (active !== session) return
        active = null
        onResult(outcome)
    }
}

private fun deviceLinkAuthErrorOutcome(errorCode: Int): CredentialOutcome =
    when (errorCode) {
        BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL,
        BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS,
        -> CredentialOutcome.Unavailable
        else -> CredentialOutcome.Cancelled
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
     * Requests fresh authentication titled [title], running [onVerified] only after verified success and failing
     * closed with [unavailableMessage] when no screen lock is configured.
     */
    fun authorize(
        @StringRes title: Int,
        @StringRes unavailableMessage: Int,
        onVerified: () -> Unit,
    )

    /** Cancels any pending challenge so a stale callback cannot run. */
    fun cancel() = Unit
}

/**
 * Coordinates one active [DeviceLinkCredentialPrompt] across a screen's protected device-linking actions.
 * Cancels pending challenges cleanly and drops late callbacks once [canCommit] turns false.
 */
internal class DeviceLinkActionGate(
    private val createPrompt: (Int) -> DeviceLinkCredentialPrompt,
    private val canCommit: () -> Boolean,
    private val onUnavailable: (Int) -> Unit,
) : DeviceLinkActionAuth {
    private var active: DeviceLinkCredentialPrompt? = null

    override fun authorize(
        @StringRes title: Int,
        @StringRes unavailableMessage: Int,
        onVerified: () -> Unit,
    ) {
        if (active != null || !canCommit()) return
        val prompt = createPrompt(title)
        active = prompt
        prompt.request { outcome ->
            if (active !== prompt) return@request
            active = null
            if (!canCommit()) return@request
            when (outcome) {
                CredentialOutcome.Verified -> onVerified()
                CredentialOutcome.Unavailable -> onUnavailable(unavailableMessage)
                CredentialOutcome.Cancelled -> Unit
            }
        }
    }

    override fun cancel() {
        val prompt = active
        active = null
        prompt?.cancel()
    }
}

/**
 * Remembers a CryptoObject-bound biometric-or-PIN gate scoped to [ownerKey]. Pending challenges are cancelled on
 * [Lifecycle.Event.ON_STOP] and on disposal, and late results are ignored once [stillCurrent] is false or the host
 * is no longer started.
 */
@Composable
internal fun rememberDeviceLinkActionAuth(
    ownerKey: Any?,
    stillCurrent: () -> Boolean,
    onUnavailable: (Int) -> Unit,
): DeviceLinkActionAuth {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestStillCurrent by rememberUpdatedState(stillCurrent)
    val latestOnUnavailable by rememberUpdatedState(onUnavailable)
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
                onUnavailable = { message -> latestOnUnavailable(message) },
            )
        }
    DisposableEffect(gate) { onDispose(gate::cancel) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { gate.cancel() }
    return gate
}
