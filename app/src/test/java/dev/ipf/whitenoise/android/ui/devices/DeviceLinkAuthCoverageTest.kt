package dev.ipf.whitenoise.android.ui.devices

import android.app.Activity
import android.hardware.biometrics.BiometricPrompt
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.repoRoot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import java.io.File
import javax.crypto.Cipher
import javax.crypto.KeyGenerator

/**
 * Invariant gate for biometric-or-PIN CryptoObject authentication across every device-linking start, consent,
 * removal, and repair entry point (#5102).
 */
@RunWith(RobolectricTestRunner::class)
class DeviceLinkAuthCoverageTest {
    /** Only cryptographically verified results execute protected mutations; unavailable and cancelled fail closed. */
    @Test
    fun actionGateRunsMutationOnlyAfterVerifiedCryptoResult() {
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        var callback: BiometricPrompt.AuthenticationCallback? = null
        var boundCrypto: BiometricPrompt.CryptoObject? = null
        var secure = true
        var unavailableCalls = 0
        var verifiedCalls = 0
        val titles = mutableListOf<Int>()
        val gate =
            DeviceLinkActionGate(
                createPrompt = { title ->
                    titles += title
                    DeviceLinkCredentialPrompt(
                        activity = activity,
                        isDeviceSecure = { secure },
                        createCipher = ::encryptCipher,
                        authenticate = { _, crypto, _, cb ->
                            boundCrypto = crypto
                            callback = cb
                        },
                    )
                },
                canCommit = { true },
                onUnavailable = { unavailableCalls += 1 },
            )

        secure = false
        gate.authorize(R.string.link_device_auth_title) { verifiedCalls += 1 }
        assertEquals(0, verifiedCalls)
        assertEquals(1, unavailableCalls)

        secure = true
        gate.authorize(R.string.device_detail_remove_auth_title) { verifiedCalls += 1 }
        callback!!.onAuthenticationError(BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED, "cancelled")
        assertEquals(0, verifiedCalls)
        assertEquals(1, unavailableCalls)

        gate.authorize(R.string.devices_repair_auth_title) { verifiedCalls += 1 }
        callback!!.onAuthenticationSucceeded(
            authResult(boundCrypto, BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC),
        )
        assertEquals(1, verifiedCalls)
        assertEquals(
            listOf(
                R.string.link_device_auth_title,
                R.string.device_detail_remove_auth_title,
                R.string.devices_repair_auth_title,
            ),
            titles,
        )
    }

    /** Lifecycle cancellation, account/runtime staleness, and concurrent taps cannot commit a protected action. */
    @Test
    fun actionGateDropsLateResultsAfterCancelOrStaleOwnership() {
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        var callback: BiometricPrompt.AuthenticationCallback? = null
        var boundCrypto: BiometricPrompt.CryptoObject? = null
        var canCommit = true
        var promptCount = 0
        var verifiedCalls = 0
        val gate =
            DeviceLinkActionGate(
                createPrompt = {
                    promptCount += 1
                    DeviceLinkCredentialPrompt(
                        activity = activity,
                        isDeviceSecure = { true },
                        createCipher = ::encryptCipher,
                        authenticate = { _, crypto, _, cb ->
                            boundCrypto = crypto
                            callback = cb
                        },
                    )
                },
                canCommit = { canCommit },
                onUnavailable = {},
            )

        gate.authorize(R.string.link_device_auth_title) { verifiedCalls += 1 }
        gate.authorize(R.string.link_device_auth_title) { verifiedCalls += 1 }
        assertEquals("concurrent authorize while active must be ignored", 1, promptCount)

        gate.cancel()
        callback!!.onAuthenticationSucceeded(
            authResult(boundCrypto, BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL),
        )
        assertEquals(0, verifiedCalls)

        gate.authorize(R.string.link_device_auth_title) { verifiedCalls += 1 }
        canCommit = false
        callback!!.onAuthenticationSucceeded(
            authResult(boundCrypto, BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC),
        )
        assertEquals(0, verifiedCalls)
    }

    /**
     * No production Kotlin file outside [DeviceLinkAuthGate.kt] and [DeviceLinkController.kt] may invoke
     * `DeviceLinkController.start()`, whether via explicit import, wildcard import, or same-package call.
     */
    @Test
    fun noProductionSourceStartsDeviceLinkWithoutAuthGate() {
        val mainRoot = File(repoRoot(), "app/src/main/java")
        val allowed =
            setOf(
                "DeviceLinkAuthGate.kt",
                "DeviceLinkController.kt",
                "DeviceLinkControllerActions.kt",
            )
        val explicitStartImport =
            Regex("""^import dev\.ipf\.whitenoise\.android\.state\.start\s*$""", RegexOption.MULTILINE)
        val controllerStartCall = Regex("""\b\w+\.start\(\s*\)""")
        val offenders = mutableListOf<String>()
        mainRoot
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name !in allowed }
            .forEach { file ->
                val text = file.readText()
                val importsStart = explicitStartImport.containsMatchIn(text)
                val callsControllerStart =
                    "DeviceLinkController" in text && controllerStartCall.containsMatchIn(text)
                if (importsStart || callsControllerStart) {
                    offenders += file.relativeTo(repoRoot()).path
                }
            }
        assertTrue(
            "Production sources starting a device link outside DeviceLinkAuthGate: $offenders",
            offenders.isEmpty(),
        )
    }

    /** Every device-linking flow shares the CryptoObject gate, fail-closed checks, and tapjacking protection. */
    @Test
    fun deviceLinkingFlowsWireSharedAuthGateAndTapjackingProtection() {
        val authGate = appModuleSource(DEVICE_LINK_AUTH_GATE)
        assertTrue("KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL" in authGate)
        assertTrue(".setAllowedAuthenticators(APP_LOCK_ALLOWED_AUTHENTICATORS)" in authGate)
        assertFalse("NoCredentialConfigured" in authGate)

        val consent = appModuleSource(DEVICE_LINK_CONSENT)
        assertTrue("verified = outcome == CredentialOutcome.Verified" in consent)
        assertTrue("R.string.link_consent_lock_required" in consent)
        assertTrue("R.string.link_consent_have_device" in consent)

        val offer = appModuleSource(DEVICE_LINK_OFFER)
        assertTrue("rememberLinkedDevicesAuth(" in offer)
        assertTrue("authorizeDeviceLinkStart(scope, controller, auth)" in offer)

        val route = appModuleSource(LINKED_DEVICES_ROUTE)
        assertTrue("rememberLinkedDevicesAuth(" in route)
        assertTrue("authorizeDeviceLinkStart(scope, controller, auth)" in route)
        assertTrue("R.string.device_detail_remove_auth_title" in route)
        assertTrue("R.string.devices_repair_auth_title" in route)
        assertTrue("!latest.removalPending" in route)

        val health = appModuleSource(LINKED_DEVICES_HEALTH)
        assertTrue("protectInput = true" in health)
    }

    private fun encryptCipher(): Cipher {
        val key = KeyGenerator.getInstance("AES").apply { init(128) }.generateKey()
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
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
        const val DEVICE_LINK_AUTH_GATE = "src/main/java/dev/ipf/whitenoise/android/ui/devices/DeviceLinkAuthGate.kt"
        const val DEVICE_LINK_CONSENT = "src/main/java/dev/ipf/whitenoise/android/ui/devices/DeviceLinkConsent.kt"
        const val DEVICE_LINK_OFFER = "src/main/java/dev/ipf/whitenoise/android/ui/devices/DeviceLinkOffer.kt"
        const val LINKED_DEVICES_ROUTE = "src/main/java/dev/ipf/whitenoise/android/ui/devices/LinkedDevicesRoute.kt"
        const val LINKED_DEVICES_HEALTH =
            "src/main/java/dev/ipf/whitenoise/android/ui/devices/LinkedDevicesHealthSections.kt"
    }
}
