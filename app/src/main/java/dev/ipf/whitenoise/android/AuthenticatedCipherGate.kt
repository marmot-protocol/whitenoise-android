package dev.ipf.whitenoise.android

import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import java.util.concurrent.Executor
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Binds a credential prompt to an authentication-per-use Android Keystore key named [keyAlias].
 *
 * A callback alone is not proof of local authentication: a hooked process can invoke it directly. A protected action
 * therefore runs only after the exact [Cipher] handed to the prompt completes an operation, which Keystore allows only
 * after a fresh authentication of a type in [keyAuthenticators] for that operation.
 */
internal class AuthenticatedCipherGate(
    private val keyAlias: String,
    private val keyAuthenticators: Int = KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
) {
    /**
     * A fresh cipher for one prompt. A key that a new biometric enrollment or lock-screen change invalidated, or
     * whose entry can no longer be read, is detected here and replaced before this prompt is shown, so it never locks
     * the user out. A key invalidated while its prompt is open fails that prompt closed and is replaced on the next
     * attempt.
     */
    fun createCipher(): Cipher =
        try {
            createCipherOnce()
        } catch (error: InvalidKeyException) {
            // A key that is merely awaiting authentication is not broken; keep that failure closed.
            if (error is UserNotAuthenticatedException) throw error
            recreateCipher()
        } catch (_: UnrecoverableKeyException) {
            recreateCipher()
        }

    private fun recreateCipher(): Cipher {
        keyStore().deleteEntry(keyAlias)
        return createCipherOnce()
    }

    private fun createCipherOnce(): Cipher =
        Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, secretKey())
        }

    private fun secretKey(): SecretKey {
        val keyStore = keyStore()
        (keyStore.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        // An entry that yields no secret key cannot authenticate anything; replace it rather than fail forever.
        if (keyStore.containsAlias(keyAlias)) keyStore.deleteEntry(keyAlias)
        return KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            .apply {
                init(
                    KeyGenParameterSpec
                        .Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setUserAuthenticationRequired(true)
                        .setUserAuthenticationParameters(0, keyAuthenticators)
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

/** Accepts only the exact cipher handed to the prompt, and only once it completes its authenticated operation. */
internal fun verifyAuthenticatedCipher(
    actualCipher: Cipher?,
    expectedCipher: Cipher?,
): Boolean {
    if (actualCipher == null || actualCipher !== expectedCipher) return false
    return runCatching { actualCipher.doFinal(AUTHENTICATED_CIPHER_CHALLENGE).isNotEmpty() }.getOrDefault(false)
}

private val AUTHENTICATED_CIPHER_CHALLENGE = "white-noise-authenticated-action".toByteArray(Charsets.UTF_8)

/**
 * A framework prompt callback that reports success only when the result carries [expectedCipher] and that cipher
 * completes. A success callback without it, or with any other cipher, is reported through [onRejected].
 */
internal class CipherBoundAuthenticationCallback(
    private val expectedCipher: Cipher,
    private val onVerified: (BiometricPrompt.AuthenticationResult) -> Unit,
    private val onRejected: () -> Unit,
    private val onError: (errorCode: Int) -> Unit,
) : BiometricPrompt.AuthenticationCallback() {
    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
        if (verifyAuthenticatedCipher(result.cryptoObject?.cipher, expectedCipher)) onVerified(result) else onRejected()
    }

    override fun onAuthenticationError(
        errorCode: Int,
        errString: CharSequence,
    ) {
        onError(errorCode)
    }
}

/**
 * Shows this prompt bound to a fresh per-use cipher from [createCipher], normally
 * [AuthenticatedCipherGate.createCipher].
 * A key creation failure propagates before any callback exists or any prompt is shown, so the caller fails closed.
 */
internal fun BiometricPrompt.authenticateWithCipher(
    createCipher: () -> Cipher,
    cancellation: CancellationSignal,
    executor: Executor,
    callback: (expectedCipher: Cipher) -> CipherBoundAuthenticationCallback,
) {
    val cipher = createCipher()
    authenticate(BiometricPrompt.CryptoObject(cipher), cancellation, executor, callback(cipher))
}
