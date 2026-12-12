package dev.ipf.whitenoise.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MainActivityAppUnlockLifecycleCoverageTest {
    private val source by lazy {
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/MainActivity.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/MainActivity.kt"),
        ).firstOrNull(File::isFile)?.readText() ?: error("Missing MainActivity.kt source file")
    }
    private val appSource by lazy {
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/ui/WhiteNoiseApp.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/ui/WhiteNoiseApp.kt"),
        ).firstOrNull(File::isFile)?.readText() ?: error("Missing WhiteNoiseApp.kt source file")
    }

    /**
     * The unlock prompt is attached in onCreate before Compose, and a request reuses it instead of building a new one.
     */
    @Test
    fun biometricPromptIsInstalledBeforeComposeAndNotConstructedByTheLaunchFunction() {
        val installIndex = source.indexOf("installAppUnlockPrompt()")
        val composeIndex = source.indexOf("installComposeContent()")
        val requestBody = functionBody("requestAppUnlock")

        assertTrue("BiometricPrompt callback must be attached early during onCreate", installIndex >= 0)
        assertTrue(
            "BiometricPrompt callback must be attached before Compose requests authentication",
            composeIndex > installIndex,
        )
        assertFalse("requestAppUnlock must reuse the lifecycle-bound prompt", requestBody.contains("BiometricPrompt("))
    }

    @Test
    fun successfulUnlockRequiresKeystoreBackedCryptoBeforeCompletingTheSession() {
        val launchBody = functionBody("launchAppUnlockPrompt")
        val callbackBody = functionBody("createAppUnlockPrompt")
        val ownershipCheckIndex = callbackBody.indexOf("appState.appLock.sessions.owns(sessionId, hostId)")
        val cryptoVerificationIndex = callbackBody.indexOf("appUnlockCryptoGate.verify(result, expectedCipher)")
        val sessionCompletionIndex = callbackBody.indexOf("appState.appLock.sessions.complete(")

        assertTrue(launchBody.contains("appUnlockCryptoGate.createCryptoObject()"))
        assertTrue(launchBody.contains("appUnlockPromptHostState.expectedCipher = cryptoObject.cipher"))
        assertTrue(launchBody.contains("appUnlockPrompt.authenticate(promptInfo, cryptoObject)"))
        assertTrue("Session ownership must be checked before consuming crypto", ownershipCheckIndex >= 0)
        assertTrue("AuthenticationResult crypto must be verified", cryptoVerificationIndex >= 0)
        assertTrue(cryptoVerificationIndex > ownershipCheckIndex)
        assertTrue(
            "Keystore-backed crypto must succeed before the app unlock session completes",
            sessionCompletionIndex > cryptoVerificationIndex,
        )
    }

    @Test
    fun promptHostStateIsVisibleToAndroidxReflection() {
        assertTrue(source.contains("internal class AppUnlockPromptHostState : ViewModel()"))
        assertFalse(source.contains("private class AppUnlockPromptHostState : ViewModel()"))
    }

    @Test
    fun recreatedActivityReattachesWithoutLaunchingTheSameSessionAgain() {
        val installBody = functionBody("installAppUnlockPrompt")
        val requestBody = functionBody("requestAppUnlock")

        assertTrue(installBody.contains("shouldReattachAppUnlockPrompt("))
        assertTrue(installBody.contains("retainedHostSessionMatches = appUnlockPromptHostState.sessionId == sessionId"))
        assertTrue(installBody.contains("appState.appLock.sessions.activeSessionId?.takeIf { sessionId ->"))
        assertTrue(installBody.contains("replaceExistingHost = true"))
        assertTrue(installBody.contains("appState.appLock.sessions.clear()"))
        assertTrue(installBody.contains("prompt-not-retained"))
        assertTrue(installBody.contains("if (abandonedSession) appState.appLock.requestUnlock()"))
        assertFalse("Recreated hosts wait for the shell to resume", installBody.contains("requestAppUnlock()"))
        assertTrue(requestBody.contains("attachedAppUnlockSessionId == sessionId"))
        assertTrue(requestBody.contains("replaceExistingHost = false"))
    }

    /** Every terminal prompt callback acts only for its own session and host, and ignores stale results. */
    @Test
    fun everyTerminalCallbackIsBoundToTheCurrentSession() {
        val callbackBody = functionBody("createAppUnlockPrompt")

        assertTrue(callbackBody.contains("if (sessionId == null || hostId == null) return"))
        assertTrue(callbackBody.contains("appState.appLock.markUnlockSucceeded("))
        assertTrue(callbackBody.contains("appState.appLock.sessions.terminate("))
        assertTrue(
            callbackBody.contains(
                "foregroundReturnExpiryElapsedRealtime(",
            ),
        )
        assertTrue(callbackBody.contains("stale-success-ignored"))
        assertTrue(callbackBody.contains("stale-error-ignored"))
        assertTrue(source.contains("appState.appLock.sessions.clearForegroundReturn()"))
    }

    @Test
    fun unlockOwnershipAndDiagnosticsUseDedicatedPrivacySafeBoundaries() {
        assertTrue(source.contains("appUnlockHostIds.incrementAndGet()"))
        assertTrue(source.contains("hostId = appUnlockHostId"))
        assertTrue(source.contains("createAppUnlockPrompt(sessionId = sessionId, hostId = appUnlockHostId)"))
        assertTrue(source.contains("if (!BuildConfig.DEBUG && !BuildConfig.ENABLE_PERFORMANCE_TEST_SELECTORS) return"))
        assertFalse(source.contains("authentication_type="))
        assertFalse(source.contains("error_code="))
    }

    @Test
    fun protectedRetryCannotReplaceAnActivePlatformPrompt() {
        assertTrue(appSource.contains("onRetry = { appState.appLock.requestUnlock() }"))
        assertFalse(appSource.contains("retryAppUnlock"))
    }

    /** App Lock settings weakening, Dialog FLAG_SECURE, deep-link gating, and voice capture fail closed (#5130). */
    @Test
    fun appLockPrivacySettingsDialogSecureFlagAndDeepLinkBoundariesHold() {
        val privacy = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/settings/DevicePrivacyScreen.kt")
        assertTrue(
            "DevicePrivacyScreen must create a device-credential challenge",
            "rememberDeviceCredentialChallenge(" in privacy,
        )
        assertTrue(
            "Disabling App Lock must route through requestAppLockRequiredChange",
            "requestAppLockRequiredChange(" in privacy,
        )
        assertTrue(
            "Weakening Auto-Lock must route through requestAppLockDelayChange",
            "requestAppLockDelayChange(" in privacy,
        )

        val secureFlag = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/common/WindowSecureFlag.kt")
        val flagBody = secureFlag.functionBody("WindowSecureFlag")
        assertTrue("WindowSecureFlag must resolve Compose DialogWindowProvider", "DialogWindowProvider" in flagBody)
        assertTrue(
            "WindowSecureFlag must retain FLAG_SECURE on dialog windows while preserving existing secure flags",
            "dialogWindow?.retainSecureFlag(preserveExisting = true)" in flagBody,
        )
        assertTrue(
            "WindowSecureFlag must release FLAG_SECURE on dialog windows",
            "dialogWindow?.releaseSecureFlag()" in flagBody,
        )

        val inboundLinks = appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/InboundLinkEffect.kt")
        val effectBody = inboundLinks.functionBody("InboundLinkEffect")
        val lockGuard = effectBody.indexOf("if (appState.appLock.screenVisible || appState.appLock.evaluationPending)")
        val chatLinkParse = effectBody.indexOf("ChatLink.parse(payload)")
        assertTrue(
            "InboundLinkEffect must gate all deep links on App Lock before parsing",
            lockGuard >= 0 && lockGuard < chatLinkParse,
        )

        val appLock = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppLockController.kt")
        assertTrue(
            "AppLockController.stopPrivateAudio must interrupt voice recording",
            "stopVoiceRecording()" in appLock.functionBody("stopPrivateAudio"),
        )
    }

    private fun functionBody(name: String): String {
        val signature = "private fun $name("
        val start = source.indexOf(signature)
        check(start >= 0) { "Missing $signature" }
        val bodyStart = source.indexOf('{', start)
        check(bodyStart >= 0) { "Missing body for $signature" }
        var depth = 0
        for (index in bodyStart until source.length) {
            when (source[index]) {
                '{' -> depth += 1
                '}' -> {
                    depth -= 1
                    if (depth == 0) return source.substring(bodyStart + 1, index)
                }
            }
        }
        error("Unterminated body for $signature")
    }
}
