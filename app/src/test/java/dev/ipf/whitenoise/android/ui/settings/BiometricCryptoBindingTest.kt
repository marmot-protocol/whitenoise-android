package dev.ipf.whitenoise.android.ui.settings

import android.app.Activity
import android.hardware.biometrics.BiometricPrompt
import dev.ipf.whitenoise.android.ui.devices.CredentialOutcome
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkCredentialPrompt
import dev.ipf.whitenoise.android.ui.devices.verifyDeviceLinkConsentResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/** Verifies Keystore CryptoObject binding on raw-key export and device-link consent prompts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BiometricCryptoBindingTest {
    /** Raw-key export cipher verification accepts only the exact initialized cipher and fails closed on errors. */
    @Test
    fun rawKeyExportCipherVerificationEnforcesExactCipherAndFailsClosed() {
        val expected = encryptCipher()
        val forged = encryptCipher()
        assertFalse(verifyRawKeyExportCipher(forged, expected))
        assertFalse(verifyRawKeyExportCipher(null, expected))
        assertFalse(verifyRawKeyExportCipher(expected, null))
        val uninitialized = Cipher.getInstance(TRANSFORMATION)
        assertFalse(verifyRawKeyExportCipher(uninitialized, uninitialized))
        val decrypt = decryptCipher()
        assertFalse(verifyRawKeyExportCipher(decrypt, decrypt))
        assertTrue(verifyRawKeyExportCipher(expected, expected))
    }

    /** Device-link consent accepts strong biometric or device credential with the exact bound cipher (#5102). */
    @Test
    fun deviceLinkConsentVerificationRequiresDeviceCredentialAndExactCipher() {
        val expected = encryptCipher()
        val forged = encryptCipher()
        assertFalse(
            verifyDeviceLinkConsentResult(
                UNKNOWN_AUTHENTICATION_RESULT_TYPE,
                expected,
                expected,
            ),
        )
        assertFalse(
            verifyDeviceLinkConsentResult(
                BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC,
                forged,
                expected,
            ),
        )
        assertFalse(
            verifyDeviceLinkConsentResult(
                BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL,
                forged,
                expected,
            ),
        )
        assertFalse(
            verifyDeviceLinkConsentResult(
                BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL,
                null,
                expected,
            ),
        )
        assertTrue(
            verifyDeviceLinkConsentResult(
                BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC,
                expected,
                expected,
            ),
        )
        val deviceCredentialExpected = encryptCipher()
        assertTrue(
            verifyDeviceLinkConsentResult(
                BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL,
                deviceCredentialExpected,
                deviceCredentialExpected,
            ),
        )
    }

    /** RawKeyExportPrompt binds a CryptoObject and authorizes only when the exact authenticated cipher returns. */
    @Test
    fun rawKeyExportPromptRequiresMatchingAuthenticatedCryptoObject() {
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        var boundCrypto: BiometricPrompt.CryptoObject? = null
        var callback: BiometricPrompt.AuthenticationCallback? = null
        var cipherToIssue = encryptCipher()
        var unavailable = 0
        var authenticated = 0
        val prompt =
            RawKeyExportPrompt(
                activity = activity,
                isCredentialAvailable = { true },
                createCipher = { cipherToIssue },
                authenticate = { _, _, crypto, _, cb ->
                    boundCrypto = crypto
                    callback = cb
                },
                onUnavailable = { unavailable++ },
            )

        // Forged cipher in callback is rejected.
        prompt.request { authenticated++ }
        assertSame(cipherToIssue, boundCrypto?.cipher)
        callback!!.onAuthenticationSucceeded(
            authResult(
                BiometricPrompt.CryptoObject(encryptCipher()),
                BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC,
            ),
        )
        assertEquals(0, authenticated)

        // Null CryptoObject in callback is rejected.
        cipherToIssue = encryptCipher()
        prompt.request { authenticated++ }
        callback!!.onAuthenticationSucceeded(
            authResult(null, BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL),
        )
        assertEquals(0, authenticated)

        // Exact bound CryptoObject succeeds (both biometric and device-credential flows).
        cipherToIssue = encryptCipher()
        prompt.request { authenticated++ }
        callback!!.onAuthenticationSucceeded(
            authResult(boundCrypto, BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL),
        )
        assertEquals(1, authenticated)
        assertEquals(0, unavailable)

        // Cancelled prompt ignores late success callbacks.
        cipherToIssue = encryptCipher()
        prompt.request { authenticated++ }
        prompt.cancel()
        callback!!.onAuthenticationSucceeded(
            authResult(boundCrypto, BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC),
        )
        assertEquals(1, authenticated)
    }

    /** RawKeyExportPrompt reports unavailable when credentials are missing or cipher setup fails. */
    @Test
    fun rawKeyExportPromptReportsUnavailableWhenCredentialOrCipherFails() {
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        var unavailable = 0
        var authenticated = 0
        val noCredential =
            RawKeyExportPrompt(
                activity = activity,
                isCredentialAvailable = { false },
                onUnavailable = { unavailable++ },
            )
        noCredential.request { authenticated++ }
        assertEquals(1, unavailable)
        assertEquals(0, authenticated)

        val brokenCipher =
            RawKeyExportPrompt(
                activity = activity,
                isCredentialAvailable = { true },
                createCipher = { error("keystore unavailable") },
                onUnavailable = { unavailable++ },
            )
        brokenCipher.request { authenticated++ }
        assertEquals(2, unavailable)
        assertEquals(0, authenticated)
    }

    /** DeviceLinkCredentialPrompt accepts biometric or device credential with the exact bound CryptoObject (#5102). */
    @Test
    fun deviceLinkCredentialPromptRequiresDeviceCredentialAndMatchingCryptoObject() {
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        var boundCrypto: BiometricPrompt.CryptoObject? = null
        var callback: BiometricPrompt.AuthenticationCallback? = null
        var cipherToIssue = encryptCipher()
        val outcomes = mutableListOf<CredentialOutcome>()
        val prompt =
            DeviceLinkCredentialPrompt(
                activity = activity,
                isDeviceSecure = { true },
                createCipher = { cipherToIssue },
                authenticate = { _, crypto, _, cb ->
                    boundCrypto = crypto
                    callback = cb
                },
            )

        val biometricType = BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC
        val credentialType = BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL

        // Unknown result type is rejected even with the exact cipher.
        prompt.request { outcomes += it }
        assertSame(cipherToIssue, boundCrypto?.cipher)
        callback!!.onAuthenticationSucceeded(authResult(boundCrypto, UNKNOWN_AUTHENTICATION_RESULT_TYPE))

        // Biometric authentication with the exact bound cipher verifies.
        cipherToIssue = encryptCipher()
        prompt.request { outcomes += it }
        callback!!.onAuthenticationSucceeded(authResult(boundCrypto, biometricType))

        // Device credential with a forged cipher is rejected.
        cipherToIssue = encryptCipher()
        prompt.request { outcomes += it }
        callback!!.onAuthenticationSucceeded(authResult(BiometricPrompt.CryptoObject(encryptCipher()), credentialType))

        // Device credential with the exact bound cipher verifies.
        cipherToIssue = encryptCipher()
        prompt.request { outcomes += it }
        callback!!.onAuthenticationSucceeded(authResult(boundCrypto, credentialType))

        // Cancelled prompt ignores late callbacks.
        cipherToIssue = encryptCipher()
        prompt.request { outcomes += it }
        prompt.cancel()
        callback!!.onAuthenticationSucceeded(authResult(boundCrypto, credentialType))
        val expected =
            listOf(
                CredentialOutcome.Cancelled,
                CredentialOutcome.Verified,
                CredentialOutcome.Cancelled,
                CredentialOutcome.Verified,
            )
        assertEquals(expected, outcomes)
    }

    /** Every BiometricPrompt error code on a secure device fails closed and never authorizes an action (#5102). */
    @Test
    fun deviceLinkCredentialPromptFailsClosedOnEveryPromptErrorAndMissingLock() {
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        var promptLaunches = 0
        val unlockedPrompt =
            DeviceLinkCredentialPrompt(
                activity = activity,
                isDeviceSecure = { false },
                createCipher = ::encryptCipher,
                authenticate = { _, _, _, _ -> promptLaunches += 1 },
            )
        val noLockOutcomes = mutableListOf<CredentialOutcome>()
        unlockedPrompt.request { noLockOutcomes += it }
        assertEquals(listOf(CredentialOutcome.Unavailable), noLockOutcomes)
        assertEquals(0, promptLaunches)

        val errorCodes =
            listOf(
                BiometricPrompt.BIOMETRIC_ERROR_CANCELED,
                BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT,
                BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE,
                BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT,
                BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT_PERMANENT,
                BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS,
                BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL,
                BiometricPrompt.BIOMETRIC_ERROR_NO_SPACE,
                BiometricPrompt.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED,
                BiometricPrompt.BIOMETRIC_ERROR_TIMEOUT,
                BiometricPrompt.BIOMETRIC_ERROR_UNABLE_TO_PROCESS,
                BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED,
                BiometricPrompt.BIOMETRIC_ERROR_VENDOR,
            )
        errorCodes.forEach { code ->
            var callback: BiometricPrompt.AuthenticationCallback? = null
            val prompt =
                DeviceLinkCredentialPrompt(
                    activity = activity,
                    isDeviceSecure = { true },
                    createCipher = ::encryptCipher,
                    authenticate = { _, _, _, cb -> callback = cb },
                )
            var outcome: CredentialOutcome? = null
            prompt.request { outcome = it }
            callback!!.onAuthenticationError(code, "error-$code")
            val expected =
                if (code == BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL) {
                    CredentialOutcome.Unavailable
                } else {
                    CredentialOutcome.Cancelled
                }
            assertEquals("error code $code must fail closed", expected, outcome)
        }
    }

    private fun encryptCipher(): Cipher {
        val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
        return Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
    }

    private fun decryptCipher(): Cipher {
        val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
        return Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, ByteArray(12)))
        }
    }

    private fun authResult(
        crypto: BiometricPrompt.CryptoObject?,
        authenticationType: Int,
    ): BiometricPrompt.AuthenticationResult =
        BiometricPrompt.AuthenticationResult::class.java
            .getDeclaredConstructor(BiometricPrompt.CryptoObject::class.java, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .newInstance(crypto, authenticationType)

    private companion object {
        const val UNKNOWN_AUTHENTICATION_RESULT_TYPE = -1
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
