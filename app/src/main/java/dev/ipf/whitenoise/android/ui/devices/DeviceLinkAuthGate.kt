@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import android.app.Activity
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
import dev.ipf.whitenoise.android.state.AppLockController
import dev.ipf.whitenoise.android.state.DeviceLinkController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isAppLockCredentialAvailable
import dev.ipf.whitenoise.android.state.start
import dev.ipf.whitenoise.android.ui.common.PasscodeChallengeHostState
import dev.ipf.whitenoise.android.ui.common.rememberPasscodeChallengeHost
import dev.ipf.whitenoise.android.ui.findActivity
import dev.ipf.whitenoise.android.verifyExpectedAuthCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.crypto.Cipher

internal enum class CredentialOutcome {
    Verified,
    NoCredentialConfigured,
    Cancelled,
    Unavailable,
    ;

    /** True when the user authenticated or when no screen lock / biometric is configured on this device. */
    val allowsAction: Boolean
        get() = this == Verified || this == NoCredentialConfigured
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

    /**
     * Launches a fresh CryptoObject-bound prompt when a screen lock or strong biometric is enrolled, or returns
     * [CredentialOutcome.NoCredentialConfigured] immediately when none is configured.
     */
    fun request(onResult: (CredentialOutcome) -> Unit) {
        if (active != null) return
        val host = activity?.takeUnless { it.isFinishing || it.isDestroyed }
        when {
            host == null -> onResult(CredentialOutcome.Cancelled)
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

    /** Cancels any active prompt and retires its callback synchronously. */
    fun cancel() {
        val session = active
        active = null
        session?.cancel()
    }

    /** Bridges framework biometric callbacks to [verifyDeviceLinkConsentResult] for this exact [session]. */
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

    /** Delivers only the first terminal outcome for [session]. */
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

/**
 * Maps framework prompt errors to fail-closed outcomes; [CredentialOutcome.NoCredentialConfigured] is only reachable
 * from the pre-prompt `!isDeviceSecure(host)` check so a prompt error can never bypass the bound cipher.
 */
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
 * Coordinates one active [DeviceLinkCredentialPrompt] across a screen's protected device-linking actions.
 * Cancels pending challenges cleanly and drops late callbacks once [canCommit] turns false.
 */
internal class DeviceLinkActionGate(
    private val createPrompt: (Int) -> DeviceLinkCredentialPrompt,
    private val canCommit: () -> Boolean,
    private val onUnavailable: () -> Unit,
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
            if (!canCommit()) return@request
            when {
                outcome.allowsAction -> onVerified()
                outcome == CredentialOutcome.Unavailable -> onUnavailable()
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
    onUnavailable: () -> Unit,
    appLock: AppLockController? = null,
): DeviceLinkActionAuth {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestStillCurrent by rememberUpdatedState(stillCurrent)
    val latestOnUnavailable by rememberUpdatedState(onUnavailable)
    val activity = context.findActivity()
    val passcodeHost = appLock?.let { rememberPasscodeChallengeHost(it) }
    val deviceGate =
        remember(activity, ownerKey, appLock) {
            DeviceLinkActionGate(
                createPrompt = { title ->
                    DeviceLinkCredentialPrompt(
                        activity = activity,
                        authenticate = { host, crypto, session, callback ->
                            authenticateDeviceLinkPrompt(host, title, crypto, session, callback)
                        },
                    )
                },
                canCommit = {
                    appLock?.usesPasscodeCover != true &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                        latestStillCurrent()
                },
                onUnavailable = { latestOnUnavailable() },
            )
        }
    val gate =
        remember(deviceGate, appLock, passcodeHost) {
            object : DeviceLinkActionAuth {
                /** Authorizes a link only while its account and lifecycle are still current. */
                override fun authorize(
                    title: Int,
                    onVerified: () -> Unit,
                ) {
                    if (appLock?.usesPasscodeCover == true && passcodeHost != null) {
                        val canCommit = {
                            lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && latestStillCurrent()
                        }
                        if (!canCommit()) return
                        passcodeHost.request(
                            titleRes = title,
                            allowBiometricShortcut = true,
                        ) {
                            if (canCommit()) onVerified()
                        }
                    } else {
                        deviceGate.authorize(title, onVerified)
                    }
                }

                /** Cancels both prompt types even if the configured method has changed. */
                override fun cancel() {
                    passcodeHost?.cancel()
                    deviceGate.cancel()
                }
            }
        }
    DisposableEffect(gate) { onDispose(gate::cancel) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { gate.cancel() }
    return gate
}

/** Delivers a result only if the comparison is current and the prompt matches the active credential. */
internal fun requestConsentCredential(
    device: DeviceLinkCredentialPrompt,
    appLock: AppLockController?,
    passcodeHost: PasscodeChallengeHostState?,
    canReveal: () -> Boolean,
    onResult: (CredentialOutcome) -> Unit,
) {
    if (appLock?.usesPasscodeCover == true && passcodeHost != null) {
        passcodeHost.request(
            titleRes = R.string.app_lock_passcode_auth_title,
            allowBiometricShortcut = true,
        ) {
            if (canReveal()) onResult(CredentialOutcome.Verified)
        }
    } else {
        device.request { outcome ->
            if (canReveal() && appLock?.usesPasscodeCover != true) onResult(outcome)
        }
    }
}

/** Remembers the active account's device-linking auth gate for Settings -> Devices. */
@Composable
internal fun rememberLinkedDevicesAuth(
    appState: WhiteNoiseAppState,
    controller: DeviceLinkController,
    key: Pair<String, Int>,
): DeviceLinkActionAuth =
    rememberDeviceLinkActionAuth(
        ownerKey = key,
        stillCurrent = {
            appState.activeAccountRef == controller.accountRef && appState.runtimeGeneration == key.second
        },
        onUnavailable = { appState.present(R.string.link_device_action_failed) },
        appLock = appState.appLock,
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
