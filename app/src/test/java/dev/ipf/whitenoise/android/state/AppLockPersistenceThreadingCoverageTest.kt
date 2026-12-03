package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLockPersistenceThreadingCoverageTest {
    private val appState = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt")
    private val controller = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppLockController.kt")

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

    /** App Lock being disabled skips biometric IPC at launch and on lifecycle transitions. */
    @Test
    fun disabledAppLockSkipsLifecycleCredentialProbes() {
        assertTrue("startup must provisionally protect a configured lock", "mutableStateOf(required)" in controller)
        assertFalse(
            "construction must not probe device credentials",
            "mutableStateOf(required && isAppLockCredentialAvailable" in controller,
        )
        val firstDecision = controller.functionBody("deferForegroundDecision")
        val cover = firstDecision.indexOf("showScreen()")
        val io = firstDecision.indexOf("withContext(persistenceDispatcher)")
        val check = firstDecision.indexOf("isAppLockCredentialAvailable(context)")
        assertTrue(cover >= 0 && io > cover && check > io)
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
