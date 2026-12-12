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

    /** Device-link consent requires biometric or device-credential result type and the exact authenticated cipher. */
    @Test
    fun deviceLinkConsentVerificationAcceptsBiometricOrDeviceCredentialAndExactCipher() {
        val expectedBiometric = encryptCipher()
        val expectedCredential = encryptCipher()
        val forged = encryptCipher()
        assertFalse(
            verifyDeviceLinkConsentResult(
                UNKNOWN_AUTH_RESULT_TYPE,
                expectedBiometric,
                expectedBiometric,
            ),
        )
        assertFalse(
            verifyDeviceLinkConsentResult(
                BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC,
                forged,
                expectedBiometric,
            ),
        )
        assertFalse(
            verifyDeviceLinkConsentResult(
                BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC,
                null,
                expectedBiometric,
            ),
        )
        assertFalse(
            verifyDeviceLinkConsentResult(
                BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL,
                forged,
                expectedCredential,
            ),
        )
        assertFalse(
            verifyDeviceLinkConsentResult(
                BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL,
                null,
                expectedCredential,
            ),
        )
        assertTrue(
            verifyDeviceLinkConsentResult(
                BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC,
                expectedBiometric,
                expectedBiometric,
            ),
        )
        assertTrue(
            verifyDeviceLinkConsentResult(
                BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL,
                expectedCredential,
                expectedCredential,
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

    /** DeviceLinkCredentialPrompt accepts biometric or device credential only with the exact bound CryptoObject. */
    @Test
    fun deviceLinkCredentialPromptAcceptsBiometricOrDeviceCredentialAndMatchingCryptoObject() {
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

        // Unknown result type is rejected even with the exact cipher.
        prompt.request { outcomes += it }
        assertSame(cipherToIssue, boundCrypto?.cipher)
        callback!!.onAuthenticationSucceeded(
            authResult(boundCrypto, UNKNOWN_AUTH_RESULT_TYPE),
        )
        assertEquals(listOf(CredentialOutcome.Cancelled), outcomes)

        // Biometric with a forged cipher is rejected.
        cipherToIssue = encryptCipher()
        prompt.request { outcomes += it }
        callback!!.onAuthenticationSucceeded(
            authResult(
                BiometricPrompt.CryptoObject(encryptCipher()),
                BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC,
            ),
        )
        assertEquals(listOf(CredentialOutcome.Cancelled, CredentialOutcome.Cancelled), outcomes)

        // Device credential with a forged cipher is rejected.
        cipherToIssue = encryptCipher()
        prompt.request { outcomes += it }
        callback!!.onAuthenticationSucceeded(
            authResult(
                BiometricPrompt.CryptoObject(encryptCipher()),
                BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL,
            ),
        )
        assertEquals(
            listOf(CredentialOutcome.Cancelled, CredentialOutcome.Cancelled, CredentialOutcome.Cancelled),
            outcomes,
        )

        // Biometric with the exact bound cipher verifies.
        cipherToIssue = encryptCipher()
        prompt.request { outcomes += it }
        callback!!.onAuthenticationSucceeded(
            authResult(boundCrypto, BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC),
        )
        assertEquals(CredentialOutcome.Verified, outcomes.last())

        // Device credential with the exact bound cipher verifies.
        cipherToIssue = encryptCipher()
        prompt.request { outcomes += it }
        callback!!.onAuthenticationSucceeded(
            authResult(boundCrypto, BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL),
        )
        assertEquals(CredentialOutcome.Verified, outcomes.last())
        assertEquals(5, outcomes.size)

        // Cancelled prompt ignores late callbacks.
        cipherToIssue = encryptCipher()
        prompt.request { outcomes += it }
        prompt.cancel()
        callback!!.onAuthenticationSucceeded(
            authResult(boundCrypto, BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC),
        )
        assertEquals(5, outcomes.size)
    }

    /** DeviceLinkCredentialPrompt fails closed with Unavailable when no screen lock or keystore key is available. */
    @Test
    fun deviceLinkCredentialPromptFailsClosedWhenLockOrKeystoreUnavailable() {
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        val outcomes = mutableListOf<CredentialOutcome>()

        DeviceLinkCredentialPrompt(
            activity = activity,
            isDeviceSecure = { false },
        ).request { outcomes += it }

        DeviceLinkCredentialPrompt(
            activity = activity,
            isDeviceSecure = { true },
            createCipher = { error("keystore unavailable") },
        ).request { outcomes += it }

        var callback: BiometricPrompt.AuthenticationCallback? = null
        val errorPrompt =
            DeviceLinkCredentialPrompt(
                activity = activity,
                isDeviceSecure = { true },
                createCipher = { encryptCipher() },
                authenticate = { _, _, _, cb -> callback = cb },
            )
        errorPrompt.request { outcomes += it }
        callback!!.onAuthenticationError(BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL, "no credential")

        errorPrompt.request { outcomes += it }
        callback!!.onAuthenticationError(BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS, "no biometrics")

        errorPrompt.request { outcomes += it }
        callback!!.onAuthenticationError(BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED, "cancelled")

        assertEquals(
            listOf(
                CredentialOutcome.Unavailable,
                CredentialOutcome.Unavailable,
                CredentialOutcome.Unavailable,
                CredentialOutcome.Unavailable,
                CredentialOutcome.Cancelled,
            ),
            outcomes,
        )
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
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val UNKNOWN_AUTH_RESULT_TYPE = -1
    }
}
