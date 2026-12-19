package dev.ipf.whitenoise.android

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricPrompt
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Result of preparing the biometric-only Keystore cipher for a passcode-mode unlock or re-check. */
internal sealed interface PasscodeBiometricCipherResult {
    data class Ready(
        val cipher: Cipher,
    ) : PasscodeBiometricCipherResult

    /** A new biometric was enrolled (or screen lock removed), permanently invalidating the shortcut key. */
    data object InvalidatedByEnrollment : PasscodeBiometricCipherResult

    /** No shortcut key is currently enrolled in Android Keystore. */
    data object NotEnrolled : PasscodeBiometricCipherResult

    /** Transient or hardware failure prevented cipher initialization. */
    data object Unavailable : PasscodeBiometricCipherResult
}

/**
 * Biometric-only, auth-per-use Keystore gate for the optional White Noise passcode fingerprint/face shortcut.
 *
 * Unlike [KeystoreAuthCryptoGate]:
 * - Allows ONLY `AUTH_BIOMETRIC_STRONG` (never `AUTH_DEVICE_CREDENTIAL`).
 * - Enables `setInvalidatedByBiometricEnrollment(true)`.
 * - NEVER silently rotates the key on [KeyPermanentlyInvalidatedException] during unlock; a new biometric
 *   enrollment must disable the shortcut until the user verifies their White Noise passcode and re-enables it.
 */
internal class PasscodeBiometricCryptoGate(
    private val keyAlias: String = KEY_ALIAS,
) {
    /**
     * Generates a fresh biometric-only enrollment-invalidated key and initializes an enrollment cipher.
     * Call ONLY after verifying the user's White Noise passcode (or right after passcode setup).
     */
    fun enrollAndCreateCipher(): Cipher {
        deleteKey()
        val key = generateKey()
        return Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, key)
        }
    }

    /**
     * Loads the existing biometric-only key and initializes an unlock cipher without ever rotating an
     * invalidated key.
     */
    fun createUnlockCipher(): PasscodeBiometricCipherResult {
        return try {
            val key =
                loadKeystore().getKey(keyAlias, null) as? SecretKey
                    ?: return PasscodeBiometricCipherResult.NotEnrolled
            val cipher =
                Cipher.getInstance(TRANSFORMATION).apply {
                    init(Cipher.ENCRYPT_MODE, key)
                }
            PasscodeBiometricCipherResult.Ready(cipher)
        } catch (_: KeyPermanentlyInvalidatedException) {
            deleteKey()
            PasscodeBiometricCipherResult.InvalidatedByEnrollment
        } catch (_: Exception) {
            PasscodeBiometricCipherResult.Unavailable
        }
    }

    /** Checks the AndroidX biometric result and finalizes only the cipher used for this prompt. */
    fun verifyAndroidX(
        result: BiometricPrompt.AuthenticationResult,
        expectedCipher: Cipher?,
    ): Boolean =
        result.authenticationType == BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC &&
            verifyExpectedAuthCipher(result.cryptoObject?.cipher, expectedCipher, PASSCODE_BIOMETRIC_CHALLENGE)

    /** Verifies framework [android.hardware.biometrics.BiometricPrompt.AuthenticationResult] for sensitive actions. */
    fun verifyFramework(
        result: android.hardware.biometrics.BiometricPrompt.AuthenticationResult,
        expectedCipher: Cipher?,
    ): Boolean =
        result.authenticationType == android.hardware.biometrics.BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC &&
            verifyExpectedAuthCipher(result.cryptoObject?.cipher, expectedCipher, PASSCODE_BIOMETRIC_CHALLENGE)

    /** Deletes the shortcut key when the user disables biometrics or turns off passcode lock. */
    fun deleteKey() {
        runCatching {
            val keystore = loadKeystore()
            if (keystore.containsAlias(keyAlias)) keystore.deleteEntry(keyAlias)
        }
    }

    /** Each use needs a strong biometric. Enrollment changes invalidate this shortcut. */
    private fun generateKey(): SecretKey =
        KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            .apply {
                init(
                    KeyGenParameterSpec
                        .Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setUserAuthenticationRequired(true)
                        .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                        .setInvalidatedByBiometricEnrollment(true)
                        .build(),
                )
            }.generateKey()

    /** Open the Android Keystore without creating or replacing the shortcut key. */
    private fun loadKeystore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    companion object {
        const val KEY_ALIAS = "white_noise_passcode_biometric_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

private val PASSCODE_BIOMETRIC_CHALLENGE = "white-noise-passcode-biometric".toByteArray(Charsets.UTF_8)
