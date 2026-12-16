package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.bracedBlockAfter
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLockPersistenceThreadingCoverageTest {
    private val appState = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt")
    private val controller = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppLockController.kt")
    private val settings = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppLockSettings.kt")
    private val preferences = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppLockPreferences.kt")

    /** Protect every timestamp caller from bypassing ordered off-main persistence. */
    @Test
    fun everySecureTimestampWriteUsesTheSingleOrderedIoBoundary() {
        val write = controller.functionBody("persistTimestamp")
        val writes = Regex("AppLockPreferences.writeUnlockBaseline")
        assertEquals(0, writes.findAll(appState).count())
        assertEquals(1, writes.findAll(controller).count())
        assertTrue(appState.contains("appLockPersistenceDispatcher: CoroutineDispatcher = Dispatchers.IO"))
        assertTrue(appState.contains("persistenceDispatcher = appLockPersistenceDispatcher"))
        assertTrue(write.contains("scope.launch {"))
        val acquire = write.indexOf("timestampWriteMutex.withLock")
        val dispatch = write.indexOf("withContext(persistenceDispatcher)")
        val persist = write.indexOf("AppLockPreferences.writeUnlockBaseline")
        assertTrue(acquire >= 0 && dispatch > acquire && persist > dispatch)
        assertFalse(write.contains("cancel("))
    }

    /** App Lock being disabled skips biometric IPC, and every controller probe runs off-main. */
    @Test
    fun disabledAppLockSkipsLifecycleCredentialProbesAndAllProbesRunOffMain() {
        assertTrue("startup must provisionally protect a configured lock", "mutableStateOf(required)" in controller)
        assertFalse(
            "construction must not probe device credentials",
            "mutableStateOf(required && isAppLockCredentialAvailable" in controller,
        )
        assertEquals(
            "controller must not invoke isAppLockCredentialAvailable directly",
            0,
            Regex("isAppLockCredentialAvailable\\(").findAll(controller).count(),
        )
        assertEquals(
            "controller must only reference probeAppLockCredentialAvailability in its injected default",
            1,
            Regex("probeAppLockCredentialAvailability\\(").findAll(controller).count(),
        )
        val firstDecision = controller.functionBody("deferForegroundDecision")
        val cover = firstDecision.indexOf("showScreen()")
        val io = firstDecision.indexOf("withContext(persistenceDispatcher)")
        val check = firstDecision.indexOf("probeCredentialAvailability()")
        assertTrue(cover >= 0 && io > cover && check > io)
        for (name in listOf("refreshCredentialAvailability", "updateRequired")) {
            val body = controller.functionBody(name)
            val dispatch = body.indexOf("withContext(persistenceDispatcher)")
            val probe = body.indexOf("probeCredentialAvailability()")
            assertTrue("$name must probe credentials inside persistenceDispatcher", dispatch >= 0 && probe > dispatch)
        }
        val refresh = controller.functionBody("refreshRequiredCredential")
        val guard = refresh.indexOf("if (!required) return false")
        val probe = refresh.indexOf("refreshCredentialAvailability()")
        assertTrue("credential refresh must guard the probe", guard >= 0 && probe > guard)
        for (name in listOf("maybeShowForForeground", "requestUnlock")) {
            assertTrue("if (!refreshRequiredCredential()) return" in controller.functionBody(name))
        }
        assertTrue(
            "if (required && !initialCredentialProbePending && !evaluationPending) refreshCredentialAvailability()" in
                controller.functionBody("onAppBackgrounded"),
        )
    }

    /** Transient biometric errors fail closed and reboot or unreadable boot count expires the unlock baseline. */
    @Test
    fun appLockFailsClosedOnTransientCredentialStatusAndReboot() {
        val classifier = settings.functionBody("classifyAppLockCredentialAvailability")
        assertTrue("BiometricManager.BIOMETRIC_SUCCESS" in classifier)
        assertTrue("isDeviceSecure == true" in classifier)
        assertTrue("isDeviceSecure == false" in classifier)
        assertTrue("AppLockCredentialAvailability.ConfirmedUnavailable" in classifier)
        assertTrue("AppLockCredentialAvailability.Indeterminate" in classifier)
        val apply = controller.functionBody("applyCredentialAvailability")
        val confirmedBranch = apply.substringAfter("ConfirmedUnavailable ->").substringBefore("Indeterminate ->")
        val indeterminateBranch = apply.substringAfter("Indeterminate ->")
        assertTrue("clearLock()" in confirmedBranch)
        assertFalse("Indeterminate must never clear an active lock", "clearLock()" in indeterminateBranch)
        val showDecision = settings.functionBody("shouldShowAppLock")
        assertTrue("lastUnlockedAtElapsedRealtime == null" in showDecision)
        val toBaseline = preferences.bracedBlockAfter("private fun Map<String, String>.toAppLockBaseline(")
        assertTrue(
            "if (!sameBoot || elapsedRealtime == null || wallMillis == null) return AppLockBaseline.Expired" in
                toBaseline,
        )
    }

    /** Keep authentication decisions immediate while preserving the background eligibility gate. */
    @Test
    fun unlockAndEligibleBackgroundCallbacksPublishTheCapturedBaselineBeforeEnqueueing() {
        for (name in listOf("markUnlockSucceeded", "onAppBackgrounded")) {
            val body = controller.functionBody(name)
            // Both clocks are captured at the event on Main, never at the asynchronous write.
            val capture = body.indexOf("AppLockBaseline(nowMillis.coerceAtLeast(0L), nowElapsedRealtime)")
            val liveUpdate = body.indexOf("lastUnlockBaseline = baseline")
            val enqueue = body.indexOf("persistTimestamp(baseline)")
            assertTrue(capture >= 0 && liveUpdate > capture && enqueue > liveUpdate)
            val parameters = controller.substringAfter("fun $name(").substringBefore(") {")
            assertTrue(parameters.contains("nowElapsedRealtime: Long = SystemClock.elapsedRealtime()"))
        }
        // Every lock decision also checks the boot-relative clock, so a wall-clock change cannot extend grace.
        val decision = controller.substringAfter("private fun shouldShowAt(").substringBefore("\n\n")
        assertTrue(decision.contains("lastUnlockedAtElapsedRealtime = lastUnlock.elapsedRealtimeMillis"))
        assertTrue(decision.contains("nowElapsedRealtime = nowElapsedRealtime"))
        val background = controller.functionBody("onAppBackgrounded")
        assertTrue(background.contains("shouldRefreshAppLockDelayBaselineOnBackground("))
        assertTrue(appState.functionBody("setAppInForeground").contains("appLock.onAppBackgrounded()"))
    }
}
