package dev.ipf.whitenoise.android.state

import android.app.KeyguardManager
import android.hardware.biometrics.BiometricManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@PullRequestDeviceSmoke
class AppLockCredentialAvailabilityDeviceTest {
    @Test
    fun credentialAvailabilityMatchesPlatform() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val platform = checkNotNull(context.getSystemService(BiometricManager::class.java))
        val keyguard = checkNotNull(context.getSystemService(KeyguardManager::class.java))
        val authenticators =
            BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        val platformStatus = platform.canAuthenticate(authenticators)
        val confirmedUnavailable =
            !keyguard.isDeviceSecure &&
                (
                    platformStatus == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED ||
                        platformStatus == BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE
                )

        assertEquals(
            !confirmedUnavailable,
            isAppLockCredentialAvailable(context),
        )
    }
}
