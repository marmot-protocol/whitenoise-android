package dev.ipf.whitenoise.android.ui.settings

import android.app.Activity
import android.hardware.biometrics.BiometricPrompt
import dev.ipf.whitenoise.android.R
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
                onFailed = { if (it == R.string.toast_app_lock_screen_lock_required) unavailable++ },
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

    /** RawKeyExportPrompt reports a missing screen lock, or an unavailable unlock when cipher setup fails. */
    @Test
    fun rawKeyExportPromptReportsUnavailableWhenCredentialOrCipherFails() {
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        val failures = mutableListOf<Int>()
        var authenticated = 0
        val noCredential =
            RawKeyExportPrompt(
                activity = activity,
                isCredentialAvailable = { false },
                onFailed = { failures += it },
            )
        noCredential.request { authenticated++ }
        assertEquals(listOf(R.string.toast_app_lock_screen_lock_required), failures)
        assertEquals(0, authenticated)

        val brokenCipher =
            RawKeyExportPrompt(
                activity = activity,
                isCredentialAvailable = { true },
                createCipher = { error("keystore unavailable") },
                onFailed = { failures += it },
            )
        brokenCipher.request { authenticated++ }
        assertEquals(listOf(R.string.toast_app_lock_screen_lock_required, R.string.app_lock_auth_unavailable), failures)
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

        fun attempt(
            crypto: () -> BiometricPrompt.CryptoObject?,
            type: Int,
        ) {
            cipherToIssue = encryptCipher()
            prompt.request { outcomes += it }
            assertSame(cipherToIssue, boundCrypto?.cipher)
            callback!!.onAuthenticationSucceeded(authResult(crypto(), type))
        }

        // Unknown result type and forged ciphers are rejected.
        attempt({ boundCrypto }, UNKNOWN_AUTH_RESULT_TYPE)
        attempt({ BiometricPrompt.CryptoObject(encryptCipher()) }, BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC)
        attempt(
            { BiometricPrompt.CryptoObject(encryptCipher()) },
            BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL,
        )
        // Exact bound cipher verifies for both biometric and device credential.
        attempt({ boundCrypto }, BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC)
        attempt({ boundCrypto }, BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL)
        assertEquals(
            listOf(
                CredentialOutcome.Failed,
                CredentialOutcome.Failed,
                CredentialOutcome.Failed,
                CredentialOutcome.Verified,
                CredentialOutcome.Verified,
            ),
            outcomes,
        )

        // Cancelled prompt ignores late callbacks.
        cipherToIssue = encryptCipher()
        prompt.request { outcomes += it }
        prompt.cancel()
        callback!!.onAuthenticationSucceeded(
            authResult(boundCrypto, BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC),
        )
        assertEquals(5, outcomes.size)
    }

    /**
     * DeviceLinkCredentialPrompt proceeds without a lock prompt when no screen lock is enrolled, and fails closed
     * for every prompt error code and keystore failure when a screen lock is enrolled.
     */
    @Test
    fun deviceLinkCredentialPromptProceedsWhenUnenrolledAndFailsClosedOnEnrolledErrors() {
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        val outcomes = mutableListOf<CredentialOutcome>()

        // Unenrolled device (no screen lock / biometrics) proceeds without requiring the user to add one.
        DeviceLinkCredentialPrompt(
            activity = activity,
            isDeviceSecure = { false },
        ).request { outcomes += it }
        assertEquals(listOf(CredentialOutcome.NoCredentialConfigured), outcomes)

        // Enrolled device with broken keystore fails closed.
        DeviceLinkCredentialPrompt(
            activity = activity,
            isDeviceSecure = { true },
            createCipher = { error("keystore unavailable") },
        ).request { outcomes += it }
        assertEquals(CredentialOutcome.Unavailable, outcomes.last())
        assertFalse(outcomes.last().allowsAction)

        // Every framework BiometricPrompt.BIOMETRIC_ERROR_* on an enrolled device fails closed.
        var callback: BiometricPrompt.AuthenticationCallback? = null
        val errorPrompt =
            DeviceLinkCredentialPrompt(
                activity = activity,
                isDeviceSecure = { true },
                createCipher = { encryptCipher() },
                authenticate = { _, _, _, cb -> callback = cb },
            )
        val errorCodes =
            BiometricPrompt::class.java.fields
                .filter { it.name.startsWith("BIOMETRIC_ERROR_") && it.type == Int::class.javaPrimitiveType }
                .map { it.getInt(null) }
        assertTrue(errorCodes.isNotEmpty())
        errorCodes.forEach { code ->
            var outcome: CredentialOutcome? = null
            errorPrompt.request { outcome = it }
            callback!!.onAuthenticationError(code, "err-$code")
            val expected =
                when (code) {
                    BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED -> CredentialOutcome.Cancelled
                    BiometricPrompt.BIOMETRIC_ERROR_CANCELED -> CredentialOutcome.Interrupted
                    BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT,
                    BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT_PERMANENT,
                    -> CredentialOutcome.LockedOut
                    BiometricPrompt.BIOMETRIC_ERROR_TIMEOUT -> CredentialOutcome.TimedOut
                    BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE,
                    BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT,
                    BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS,
                    BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL,
                    -> CredentialOutcome.Unavailable
                    else -> CredentialOutcome.Failed
                }
            assertEquals("error code $code", expected, outcome)
            assertFalse("error code $code must fail closed", outcome!!.allowsAction)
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
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val UNKNOWN_AUTH_RESULT_TYPE = -1
    }
}
