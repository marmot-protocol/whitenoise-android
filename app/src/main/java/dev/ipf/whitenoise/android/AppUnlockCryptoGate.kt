package dev.ipf.whitenoise.android

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricPrompt
import dev.ipf.whitenoise.android.state.AppText
import java.security.InvalidKeyException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Binds an authentication prompt to an authentication-per-use Android Keystore AES/GCM key.
 *
 * A callback alone is not sufficient proof of local authentication: a hooked process can invoke it directly.
 * Requiring the authenticated [Cipher] returned by `BiometricPrompt` to finalize a challenge proves the keystore
 * unlocked this exact operation.
 */
internal class KeystoreAuthCryptoGate(
    private val keyAlias: String,
    private val authTypes: Int,
    private val challenge: ByteArray,
) {
    /** Creates an initialized auth-per-use [Cipher], rotating an invalidated keystore entry once if needed. */
    fun createCipher(): Cipher =
        try {
            createAuthenticatedCipherOnce()
        } catch (_: InvalidKeyException) {
            keyStore().deleteEntry(keyAlias)
            createAuthenticatedCipherOnce()
        }

    /** Returns true only when [actualCipher] is [expectedCipher] and successfully finalizes the challenge. */
    fun verify(
        actualCipher: Cipher?,
        expectedCipher: Cipher?,
    ): Boolean = verifyExpectedAuthCipher(actualCipher, expectedCipher, challenge)

    private fun createAuthenticatedCipherOnce(): Cipher =
        Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, secretKey())
        }

    private fun secretKey(): SecretKey {
        val keyStore = keyStore()
        (keyStore.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        return KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            .apply {
                init(
                    KeyGenParameterSpec
                        .Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setUserAuthenticationRequired(true)
                        .setUserAuthenticationParameters(0, authTypes)
                        .build(),
                )
            }.generateKey()
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

/**
 * Binds app-unlock approval to an authentication-per-use Android Keystore key.
 *
 * A callback alone is not sufficient proof of local authentication: a hooked
 * process can invoke it directly. The sensitive state transition therefore
 * requires the authenticated [Cipher] returned by [BiometricPrompt].
 */
internal class AppUnlockCryptoGate {
    private val gate =
        KeystoreAuthCryptoGate(
            keyAlias = KEY_ALIAS,
            authTypes = KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
            challenge = APP_UNLOCK_CHALLENGE,
        )

    /** Creates a [BiometricPrompt.CryptoObject] wrapping a fresh auth-per-use Keystore cipher. */
    fun createCryptoObject(): BiometricPrompt.CryptoObject = BiometricPrompt.CryptoObject(gate.createCipher())

    /** Returns true only when [result] carries [expectedCipher] and finalizes the app-unlock challenge. */
    fun verify(
        result: BiometricPrompt.AuthenticationResult,
        expectedCipher: Cipher?,
    ): Boolean = gate.verify(result.cryptoObject?.cipher, expectedCipher)

    private companion object {
        const val KEY_ALIAS = "white_noise_app_unlock_v1"
    }
}

/** Verifies [actualCipher] is the exact [expectedCipher] instance and successfully encrypts [challenge]. */
internal fun verifyExpectedAuthCipher(
    actualCipher: Cipher?,
    expectedCipher: Cipher?,
    challenge: ByteArray,
): Boolean {
    if (actualCipher == null || actualCipher !== expectedCipher) return false
    return runCatching { actualCipher.doFinal(challenge).isNotEmpty() }.getOrDefault(false)
}

/** Verifies [actualCipher] is the exact authenticated [expectedCipher] bound to an app-unlock prompt. */
internal fun verifyExpectedAppUnlockCipher(
    actualCipher: Cipher?,
    expectedCipher: Cipher?,
): Boolean = verifyExpectedAuthCipher(actualCipher, expectedCipher, APP_UNLOCK_CHALLENGE)

private val APP_UNLOCK_CHALLENGE = "white-noise-app-unlock".toByteArray(Charsets.UTF_8)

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
