package dev.ipf.whitenoise.android

import androidx.biometric.BiometricPrompt
import dev.ipf.whitenoise.android.state.AppText
import javax.crypto.Cipher

/**
 * Binds app-unlock approval to an authentication-per-use Android Keystore key through [AuthenticatedCipherGate].
 *
 * A callback alone is not sufficient proof of local authentication: a hooked
 * process can invoke it directly. The sensitive state transition therefore
 * requires the authenticated [Cipher] returned by [BiometricPrompt].
 */
internal class AppUnlockCryptoGate {
    private val cipherGate = AuthenticatedCipherGate(APP_UNLOCK_KEY_ALIAS)

    fun createCryptoObject(): BiometricPrompt.CryptoObject = BiometricPrompt.CryptoObject(cipherGate.createCipher())

    fun verify(
        result: BiometricPrompt.AuthenticationResult,
        expectedCipher: Cipher?,
    ): Boolean = verifyAuthenticatedCipher(result.cryptoObject?.cipher, expectedCipher)
}

private const val APP_UNLOCK_KEY_ALIAS = "white_noise_app_unlock_v1"

internal fun foregroundReturnExpiryElapsedRealtime(
    nowElapsedRealtime: Long,
    hostResumed: Boolean,
): Long? {
    if (hostResumed) return null
    return nowElapsedRealtime.coerceAtMost(Long.MAX_VALUE - APP_UNLOCK_FOREGROUND_HANDOFF_MILLIS) +
        APP_UNLOCK_FOREGROUND_HANDOFF_MILLIS
}

internal fun appLockAuthErrorMessage(errorCode: Int): AppText =
    when (errorCode) {
        BiometricPrompt.ERROR_CANCELED,
        BiometricPrompt.ERROR_USER_CANCELED,
        BiometricPrompt.ERROR_NEGATIVE_BUTTON,
        -> AppText.Resource(R.string.app_lock_auth_cancelled)
        BiometricPrompt.ERROR_LOCKOUT,
        BiometricPrompt.ERROR_LOCKOUT_PERMANENT,
        -> AppText.Resource(R.string.app_lock_auth_locked)
        BiometricPrompt.ERROR_TIMEOUT -> AppText.Resource(R.string.app_lock_auth_timed_out)
        BiometricPrompt.ERROR_HW_NOT_PRESENT,
        BiometricPrompt.ERROR_HW_UNAVAILABLE,
        BiometricPrompt.ERROR_NO_BIOMETRICS,
        BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL,
        -> AppText.Resource(R.string.app_lock_auth_unavailable)
        else -> AppText.Resource(R.string.app_lock_auth_failed)
    }

private const val APP_UNLOCK_FOREGROUND_HANDOFF_MILLIS = 5_000L
