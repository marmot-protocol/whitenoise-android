package dev.ipf.whitenoise.android

import android.content.Context
import android.os.SystemClock
import androidx.biometric.BiometricPrompt
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import dev.ipf.whitenoise.android.state.APP_LOCK_PASSCODE_BIOMETRIC_AUTHENTICATORS
import dev.ipf.whitenoise.android.state.AppLockController
import dev.ipf.whitenoise.android.state.AppLockMethod
import dev.ipf.whitenoise.android.state.AppText
import kotlinx.coroutines.launch
import javax.crypto.Cipher

/** Outcome of preparing the biometric-only prompt for a White Noise passcode unlock session. */
internal sealed interface PasscodeBiometricLaunchOutcome {
    data class Launched(
        val cipher: Cipher,
        val generation: Long,
    ) : PasscodeBiometricLaunchOutcome

    data object InvalidatedByEnrollment : PasscodeBiometricLaunchOutcome

    data object NotEnrolled : PasscodeBiometricLaunchOutcome

    data object Unavailable : PasscodeBiometricLaunchOutcome
}

/**
 * Prepares and launches a `BIOMETRIC_STRONG`-only [BiometricPrompt] bound to the enrollment-invalidated
 * passcode shortcut key. Never permits `DEVICE_CREDENTIAL`.
 */
internal fun launchPasscodeBiometricUnlockPrompt(
    context: Context,
    appLock: AppLockController,
    cipherResult: PasscodeBiometricCipherResult,
    prompt: BiometricPrompt,
): PasscodeBiometricLaunchOutcome {
    val generation = appLock.passcode.credentialGeneration.get()
    return when (cipherResult) {
        is PasscodeBiometricCipherResult.Ready -> {
            val promptInfo =
                BiometricPrompt.PromptInfo
                    .Builder()
                    .setTitle(context.getString(R.string.app_lock_prompt_title))
                    .setSubtitle(context.getString(R.string.app_lock_biometric_prompt_subtitle))
                    .setAllowedAuthenticators(APP_LOCK_PASSCODE_BIOMETRIC_AUTHENTICATORS)
                    .setNegativeButtonText(context.getString(R.string.app_lock_use_passcode))
                    .build()
            runCatching {
                prompt.authenticate(promptInfo, BiometricPrompt.CryptoObject(cipherResult.cipher))
                PasscodeBiometricLaunchOutcome.Launched(cipherResult.cipher, generation)
            }.getOrElse { PasscodeBiometricLaunchOutcome.Unavailable }
        }
        PasscodeBiometricCipherResult.InvalidatedByEnrollment -> PasscodeBiometricLaunchOutcome.InvalidatedByEnrollment
        PasscodeBiometricCipherResult.NotEnrolled -> PasscodeBiometricLaunchOutcome.NotEnrolled
        PasscodeBiometricCipherResult.Unavailable -> PasscodeBiometricLaunchOutcome.Unavailable
    }
}

/**
 * Verifies a `BIOMETRIC_STRONG`-only passcode unlock callback against current mode, biometric policy,
 * lockout state, credential generation, and exact expected Keystore cipher.
 */
internal suspend fun verifyPasscodeBiometricUnlock(
    appLock: AppLockController,
    gate: PasscodeBiometricCryptoGate,
    result: BiometricPrompt.AuthenticationResult,
    expectedCipher: Cipher?,
    expectedGeneration: Long,
): Boolean =
    appLock.usesPasscodeCover &&
        appLock.passcode.method == AppLockMethod.Passcode &&
        appLock.passcode.biometricEnabled &&
        !appLock.passcode.biometricInvalidated &&
        !appLock.passcode.storageUnavailable &&
        appLock.passcode.currentLockoutRemainingMillis() == 0L &&
        appLock.passcode.credentialGeneration.get() == expectedGeneration &&
        appLock.passcode.withBiometricKey { gate.verifyAndroidX(result, expectedCipher) }

/** True when the user dismissed the biometric shortcut to enter their passcode manually. */
internal fun isPasscodeBiometricDismissError(errorCode: Int): Boolean =
    errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
        errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
        errorCode == BiometricPrompt.ERROR_CANCELED

/** Handles a failed or invalidated passcode biometric shortcut launch without rotating the invalidated key. */
internal fun handlePasscodeBiometricLaunchFailure(
    appLock: AppLockController,
    outcome: PasscodeBiometricLaunchOutcome,
) {
    when (outcome) {
        PasscodeBiometricLaunchOutcome.InvalidatedByEnrollment,
        PasscodeBiometricLaunchOutcome.NotEnrolled,
        -> appLock.passcode.handleBiometricInvalidated(appLock::markUnlockFailed)
        PasscodeBiometricLaunchOutcome.Unavailable ->
            appLock.markUnlockFailed(AppText.Resource(R.string.app_lock_auth_unavailable))
        is PasscodeBiometricLaunchOutcome.Launched -> Unit
    }
}

/** Runs the passcode-mode biometric launch flow for [activity] on [sessionId]. */
internal fun MainActivity.launchPasscodeUnlock(
    sessionId: Long,
    appLock: AppLockController,
    gate: PasscodeBiometricCryptoGate,
    prompt: BiometricPrompt,
    hostState: AppUnlockPromptHostState,
    hostId: Long,
    onTerminated: () -> Unit,
    onTrace: (String) -> Unit,
) {
    val generation = hostState.expectedCredentialGeneration
    val foregroundGeneration = hostState.expectedForegroundGeneration
    lifecycleScope.launch {
        val prepared = appLock.passcode.withBiometricKey { gate.createUnlockCipher() }
        if (!appLock.sessions.owns(sessionId, hostId)) return@launch
        val current =
            appLock.canCommitPasscodeUnlock() &&
                foregroundGeneration == appLock.foregroundAccessGeneration &&
                generation == appLock.passcode.credentialGeneration.get() &&
                appLock.passcode.canOfferBiometricShortcut(strongBiometricAvailable = true)
        if (!current || isFinishing || isDestroyed) {
            if (appLock.sessions.terminate(sessionId, hostId)) onTerminated()
            return@launch
        }
        when (val outcome = launchPasscodeBiometricUnlockPrompt(this@launchPasscodeUnlock, appLock, prepared, prompt)) {
            is PasscodeBiometricLaunchOutcome.Launched -> {
                hostState.expectedCipher = outcome.cipher
                hostState.expectedCredentialGeneration = outcome.generation
                onTrace("prompt-launched")
            }
            else -> {
                if (appLock.sessions.terminate(sessionId = sessionId, hostId = hostId)) {
                    onTerminated()
                    handlePasscodeBiometricLaunchFailure(appLock, outcome)
                    onTrace("prompt-launch-error")
                }
            }
        }
    }
}

/** Retains the exact prompt operation across Activity recreation. */
internal class AppUnlockPromptHostState : ViewModel() {
    var sessionId: Long? = null
        private set
    var expectedCipher: Cipher? = null
    var expectedMethod: AppLockMethod = AppLockMethod.DeviceCredential
        private set
    var expectedCredentialGeneration: Long = 0L
    var expectedForegroundGeneration: Long = 0L
        private set

    /** Binds the prompt to its app-lock policy, credential and foreground tenure. */
    fun bind(
        id: Long,
        method: AppLockMethod,
        generation: Long,
        foregroundGeneration: Long,
    ) {
        sessionId = id
        expectedCipher = null
        expectedMethod = method
        expectedCredentialGeneration = generation
        expectedForegroundGeneration = foregroundGeneration
    }

    /** Consumes the single Keystore operation from this prompt. */
    fun consumeCipher(): Cipher? = expectedCipher.also { expectedCipher = null }

    /** Releases all information from the completed or cancelled prompt. */
    fun clear() {
        sessionId = null
        expectedCipher = null
        expectedMethod = AppLockMethod.DeviceCredential
        expectedCredentialGeneration = 0L
        expectedForegroundGeneration = 0L
    }
}

/** Terminal result for the currently attached app unlock prompt. */
internal enum class AppUnlockPromptResult(
    val traceEvent: String,
) {
    Accepted("prompt-succeeded"),
    Rejected("prompt-crypto-failed"),
    Stale("stale-success-ignored"),
}

/** Applies a prompt result only while its exact session and Activity still own the request. */
internal fun AppLockController.finishPromptAuthentication(
    sessionId: Long,
    hostId: Long,
    verified: Boolean,
    hostResumed: Boolean,
    dismissRetainedConversation: Boolean,
): AppUnlockPromptResult {
    if (!verified) {
        return if (sessions.terminate(sessionId, hostId)) {
            markUnlockFailed(AppText.Resource(R.string.app_lock_auth_failed))
            AppUnlockPromptResult.Rejected
        } else {
            AppUnlockPromptResult.Stale
        }
    }
    val expiry = foregroundReturnExpiryElapsedRealtime(SystemClock.elapsedRealtime(), hostResumed)
    return if (sessions.complete(sessionId, hostId, expiry)) {
        markUnlockSucceeded(dismissRetainedVisibleConversation = dismissRetainedConversation)
        AppUnlockPromptResult.Accepted
    } else {
        AppUnlockPromptResult.Stale
    }
}
