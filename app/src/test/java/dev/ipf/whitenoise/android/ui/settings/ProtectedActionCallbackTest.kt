package dev.ipf.whitenoise.android.ui.settings

import android.hardware.biometrics.BiometricPrompt
import dev.ipf.whitenoise.android.frameworkAuthenticationResult
import dev.ipf.whitenoise.android.softwareGcmCipher
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import javax.crypto.Cipher

/**
 * The raw key export, reveal, copy, encrypted export and erase-all-data prompt runs its protected action only for a
 * success carrying its own authenticated cipher while the challenge is still current (#4619).
 */
@RunWith(RobolectricTestRunner::class)
class ProtectedActionCallbackTest {
    private var current = true
    private var finished = 0
    private var actions = 0

    @Test
    fun forgedSuccessWithoutCryptoObjectRetiresTheChallengeWithoutTheAction() {
        callback().onAuthenticationSucceeded(frameworkAuthenticationResult(cipher = null))

        assertEquals(1, finished)
        assertEquals(0, actions)
    }

    @Test
    fun forgedSuccessWithAnotherCipherRetiresTheChallengeWithoutTheAction() {
        callback().onAuthenticationSucceeded(frameworkAuthenticationResult(softwareGcmCipher()))

        assertEquals(1, finished)
        assertEquals(0, actions)
    }

    @Test
    fun everyErrorRetiresTheChallengeWithoutTheAction() {
        val errors =
            listOf(
                BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED,
                BiometricPrompt.BIOMETRIC_ERROR_CANCELED,
                BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT,
                BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL,
                BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE,
            )
        errors.forEach { callback().onAuthenticationError(it, "error") }

        assertEquals(errors.size, finished)
        assertEquals(0, actions)
    }

    @Test
    fun authenticatedSuccessForARetiredChallengeDoesNotRunTheAction() {
        val expected = softwareGcmCipher()
        current = false

        callback(expected).onAuthenticationSucceeded(frameworkAuthenticationResult(expected))

        assertEquals(0, actions)
    }

    @Test
    fun authenticatedSuccessRunsTheActionOnce() {
        val expected = softwareGcmCipher()
        val callback = callback(expected)
        val result = frameworkAuthenticationResult(expected)

        callback.onAuthenticationSucceeded(result)
        callback.onAuthenticationSucceeded(result)

        assertEquals(1, actions)
    }

    private fun callback(expected: Cipher = softwareGcmCipher()) =
        protectedActionCallback(
            expectedCipher = expected,
            finish = {
                finished++
                current
            },
            onAuthenticated = { actions++ },
        )
}
