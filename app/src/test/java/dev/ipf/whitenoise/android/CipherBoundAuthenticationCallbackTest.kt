package dev.ipf.whitenoise.android

import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.KeyStoreException
import java.util.concurrent.Executor
import javax.crypto.Cipher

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
        val callback = callback(softwareGcmCipher())

        callback.onAuthenticationSucceeded(frameworkAuthenticationResult(cipher = null))

        assertEquals(listOf("rejected"), events)
    }

    @Test
    fun forgedSuccessWithAnotherCipherIsRejected() {
        val callback = callback(softwareGcmCipher())

        callback.onAuthenticationSucceeded(frameworkAuthenticationResult(softwareGcmCipher()))

        assertEquals(listOf("rejected"), events)
    }

    @Test
    fun successWithUnusableExpectedCipherIsRejected() {
        val uninitialized = Cipher.getInstance(SOFTWARE_GCM_TRANSFORMATION)
        val callback = callback(uninitialized)

        callback.onAuthenticationSucceeded(frameworkAuthenticationResult(uninitialized))

        assertEquals(listOf("rejected"), events)
    }

    @Test
    fun successWithTheExpectedCipherIsVerifiedOnce() {
        val expected = softwareGcmCipher()
        val callback = callback(expected)
        val authenticated = frameworkAuthenticationResult(expected)

        callback.onAuthenticationSucceeded(authenticated)
        // The cipher's single authenticated operation is spent; a replay of the same result cannot release again.
        callback.onAuthenticationSucceeded(authenticated)

        assertEquals(listOf("verified", "rejected"), events)
    }

    @Test
    fun errorsAreReportedWithTheirCode() {
        val callback = callback(softwareGcmCipher())

        callback.onAuthenticationError(BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL, "none")

        assertEquals(listOf("error:${BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL}"), events)
    }

    /** A key that cannot be created fails before any callback exists, so no prompt result can release the action. */
    @Test
    fun keyCreationFailureShowsNoPromptAndBuildsNoCallback() {
        var callbacksBuilt = 0
        val prompt =
            BiometricPrompt
                .Builder(ApplicationProvider.getApplicationContext())
                .setTitle("title")
                .setAllowedAuthenticators(DEVICE_CREDENTIAL)
                .build()

        assertThrows(KeyStoreException::class.java) {
            prompt.authenticateWithCipher(
                createCipher = { throw KeyStoreException("keystore unavailable") },
                cancellation = CancellationSignal(),
                executor = Executor(Runnable::run),
            ) {
                callbacksBuilt++
                callback(it)
            }
        }
        assertEquals(0, callbacksBuilt)
        assertTrue(events.isEmpty())
    }

    private fun callback(expected: Cipher) =
        CipherBoundAuthenticationCallback(
            expectedCipher = expected,
            onVerified = { events += "verified" },
            onRejected = { events += "rejected" },
            onError = { code -> events += "error:$code" },
        )
}
