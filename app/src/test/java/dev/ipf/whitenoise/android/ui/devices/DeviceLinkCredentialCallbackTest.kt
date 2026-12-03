package dev.ipf.whitenoise.android.ui.devices

import android.hardware.biometrics.BiometricPrompt
import dev.ipf.whitenoise.android.frameworkAuthenticationResult
import dev.ipf.whitenoise.android.softwareGcmCipher
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import javax.crypto.Cipher

/**
 * Device linking is verified only by a device-credential success that carries the prompt's own authenticated
 * cipher (#4619).
 */
@RunWith(RobolectricTestRunner::class)
class DeviceLinkCredentialCallbackTest {
    private val outcomes = mutableListOf<CredentialOutcome>()

    @Test
    fun forgedSuccessWithoutCryptoObjectIsCancelled() {
        callback().onAuthenticationSucceeded(frameworkAuthenticationResult(cipher = null))

        assertEquals(listOf(CredentialOutcome.Cancelled), outcomes)
    }

    @Test
    fun forgedSuccessWithAnotherCipherIsCancelled() {
        callback().onAuthenticationSucceeded(frameworkAuthenticationResult(softwareGcmCipher()))

        assertEquals(listOf(CredentialOutcome.Cancelled), outcomes)
    }

    @Test
    fun authenticatedBiometricResultIsCancelled() {
        val expected = softwareGcmCipher()
        val biometric = BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC

        callback(expected).onAuthenticationSucceeded(frameworkAuthenticationResult(expected, biometric))

        assertEquals(listOf(CredentialOutcome.Cancelled), outcomes)
    }

    @Test
    fun authenticatedDeviceCredentialResultIsVerified() {
        val expected = softwareGcmCipher()

        callback(expected).onAuthenticationSucceeded(frameworkAuthenticationResult(expected))

        assertEquals(listOf(CredentialOutcome.Verified), outcomes)
    }

    @Test
    fun missingScreenLockIsUnavailableAndOtherErrorsAreCancelled() {
        callback().onAuthenticationError(BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL, "none")
        callback().onAuthenticationError(BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED, "cancelled")
        callback().onAuthenticationError(BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT, "locked")

        assertEquals(
            listOf(CredentialOutcome.Unavailable, CredentialOutcome.Cancelled, CredentialOutcome.Cancelled),
            outcomes,
        )
    }

    private fun callback(cipher: Cipher = softwareGcmCipher()) = deviceLinkCredentialCallback(cipher, outcomes::add)
}
