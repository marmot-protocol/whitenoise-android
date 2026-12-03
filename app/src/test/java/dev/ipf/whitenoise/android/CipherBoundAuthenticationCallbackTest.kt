package dev.ipf.whitenoise.android

import android.hardware.biometrics.BiometricPrompt
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import javax.crypto.Cipher
import javax.crypto.KeyGenerator

/**
 * The framework callback shared by private-key export, protected-action and device-linking prompts accepts a success
 * only with the exact cipher handed to that prompt. A hooked process that calls the success callback directly cannot
 * supply it.
 */
@RunWith(RobolectricTestRunner::class)
class CipherBoundAuthenticationCallbackTest {
    private val events = mutableListOf<String>()

    @Test
    fun forgedSuccessWithoutCryptoObjectIsRejected() {
        val callback = callback(initializedCipher())

        callback.onAuthenticationSucceeded(result(crypto = null))

        assertEquals(listOf("rejected"), events)
    }

    @Test
    fun forgedSuccessWithAnotherCipherIsRejected() {
        val callback = callback(initializedCipher())

        callback.onAuthenticationSucceeded(result(BiometricPrompt.CryptoObject(initializedCipher())))

        assertEquals(listOf("rejected"), events)
    }

    @Test
    fun successWithUnusableExpectedCipherIsRejected() {
        val uninitialized = Cipher.getInstance(TRANSFORMATION)
        val callback = callback(uninitialized)

        callback.onAuthenticationSucceeded(result(BiometricPrompt.CryptoObject(uninitialized)))

        assertEquals(listOf("rejected"), events)
    }

    @Test
    fun successWithTheExpectedCipherIsVerifiedOnce() {
        val expected = initializedCipher()
        val callback = callback(expected)
        val authenticated = result(BiometricPrompt.CryptoObject(expected))

        callback.onAuthenticationSucceeded(authenticated)
        // The cipher's single authenticated operation is spent; a replay of the same result cannot release again.
        callback.onAuthenticationSucceeded(authenticated)

        assertEquals(listOf("verified", "rejected"), events)
    }

    @Test
    fun errorsAreReportedWithTheirCode() {
        val callback = callback(initializedCipher())

        callback.onAuthenticationError(BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL, "none")

        assertEquals(listOf("error:${BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL}"), events)
    }

    private fun callback(expected: Cipher) =
        CipherBoundAuthenticationCallback(
            expectedCipher = expected,
            onVerified = { events += "verified" },
            onRejected = { events += "rejected" },
            onError = { code -> events += "error:$code" },
        )

    /** The framework result constructor is hidden from the SDK stubs, so build it the way the system would. */
    private fun result(crypto: BiometricPrompt.CryptoObject?): BiometricPrompt.AuthenticationResult =
        BiometricPrompt.AuthenticationResult::class.java
            .getConstructor(BiometricPrompt.CryptoObject::class.java, Int::class.javaPrimitiveType)
            .newInstance(crypto, BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL)

    private fun initializedCipher(): Cipher {
        val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
        return Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
