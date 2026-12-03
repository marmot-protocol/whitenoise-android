package dev.ipf.whitenoise.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.KeyGenerator

class AuthenticatedCipherGateTest {
    @Test
    fun exactExpectedCipherCompletesTheChallenge() {
        val expected = initializedCipher()

        assertTrue(verifyAuthenticatedCipher(expected, expected))
    }

    @Test
    fun usableButDifferentCipherIsRejected() {
        val expected = initializedCipher()
        val forged = initializedCipher()

        assertFalse(verifyAuthenticatedCipher(forged, expected))
    }

    @Test
    fun missingOrUnusableCipherIsRejected() {
        val expected = initializedCipher()

        assertFalse(verifyAuthenticatedCipher(null, expected))
        assertFalse(verifyAuthenticatedCipher(expected, null))
        val uninitialized = Cipher.getInstance(TRANSFORMATION)
        assertFalse(verifyAuthenticatedCipher(uninitialized, uninitialized))
    }

    /** A provider whose authenticated operation rejects finalization must fail closed, not throw. */
    @Test
    fun providerFailureDuringChallengeDoesNotEscapeVerification() {
        val decrypt = Cipher.getInstance(TRANSFORMATION)
        val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
        decrypt.init(Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, ByteArray(12)))

        // The fixed challenge is not an authenticated GCM ciphertext.
        assertFalse(verifyAuthenticatedCipher(decrypt, decrypt))
    }

    private fun initializedCipher(): Cipher {
        val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
        return Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
