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

    /** App Lock being disabled skips biometric IPC at launch and on lifecycle transitions. */
    @Test
    fun disabledAppLockSkipsLifecycleCredentialProbes() {
        assertTrue("startup must provisionally protect a configured lock", "mutableStateOf(required)" in controller)
        assertFalse(
            "construction must not probe device credentials",
            "mutableStateOf(required && isAppLockCredentialAvailable" in controller,
        )
        val refresh = controller.functionBody("refreshRequiredCredential")
        val guard = refresh.indexOf("if (!required) return false")
        val probe = refresh.indexOf("refreshCredentialAvailability()")
        assertTrue("credential refresh must guard the probe", guard >= 0 && probe > guard)
        for (name in listOf("maybeShowForForeground", "requestUnlock")) {
            assertTrue("if (!refreshRequiredCredential()) return" in controller.functionBody(name))
        }
        assertTrue(
            "maybeShowForForeground must defer when credentials are unavailable or probe is pending",
            "if (required && needsDeferredForegroundEvaluation)" in controller.functionBody("maybeShowForForeground"),
        )
        val pendingPredicate =
            controller
                .substringAfter("private val hasPendingProbeEvaluation")
                .substringBefore("\n\n")
        assertTrue("pendingBackgroundBaseline != null" in pendingPredicate)
        val deferredPredicate =
            controller
                .substringAfter("private val needsDeferredForegroundEvaluation")
                .substringBefore("\n\n")
        assertTrue("hasPendingProbeEvaluation" in deferredPredicate)
        assertTrue("!credentialAvailable" in deferredPredicate)
        assertTrue(
            "if (!required || initialCredentialProbePending || evaluationPending) return" in
                controller.functionBody("onAppBackgrounded"),
        )
    }

    /** Every controller credential probe executes inside withContext(persistenceDispatcher), never on Main. */
    @Test
    fun everyControllerCredentialProbeRunsOffMain() {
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
        assertTrue(cover >= 0 && io > cover)
        assertTrue(
            "deferForegroundDecision must probe inside withContext(persistenceDispatcher)",
            "probeCredentialAvailability()" in firstDecision.bracedBlockAfter("withContext(persistenceDispatcher)"),
        )
        val probeHelper = controller.functionBody("launchCredentialProbe")
        assertTrue(
            "launchCredentialProbe must probe credentials inside persistenceDispatcher",
            "probeCredentialAvailability()" in probeHelper.bracedBlockAfter("withContext(persistenceDispatcher)"),
        )
        for (name in listOf("refreshCredentialAvailability", "launchEnableProbe", "launchBackgroundGraceProbe")) {
            assertTrue(
                "$name must delegate probing to launchCredentialProbe",
                "launchCredentialProbe" in controller.functionBody(name),
            )
        }
        val updateRequiredBody = controller.functionBody("updateRequired")
        assertTrue(
            "updateRequired must stay idempotent when already enabled",
            "if (enabled && required)" in updateRequiredBody,
        )
        assertTrue(
            "updateRequired must delegate enabling to launchEnableProbe",
            "launchEnableProbe()" in updateRequiredBody,
        )
        assertEquals(
            "controller must call probeCredentialAvailability only inside the two off-main probe blocks",
            2,
            Regex("probeCredentialAvailability\\(\\)").findAll(controller).count(),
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
        val confirmedStatuses =
            settings
                .substringAfter("CONFIRMED_NO_CREDENTIAL_STATUSES")
                .substringBefore("\n\n")
        assertFalse(
            "BIOMETRIC_ERROR_UNSUPPORTED must not be treated as confirmed no-credential",
            "BIOMETRIC_ERROR_UNSUPPORTED" in confirmedStatuses,
        )
        val apply = controller.functionBody("applyCredentialAvailability")
        val confirmedBranch = apply.substringAfter("ConfirmedUnavailable ->").substringBefore("Indeterminate ->")
        val indeterminateBranch = apply.substringAfter("Indeterminate ->")
        assertTrue("expireBaselineForMissingCredential()" in confirmedBranch)
        assertFalse("Indeterminate must never clear an active lock", "clearLock()" in indeterminateBranch)
        assertTrue(
            "Indeterminate recovery must re-evaluate foreground lock",
            "applyRecoveredCredentialAvailability()" in indeterminateBranch,
        )
        val expire = controller.functionBody("expireBaselineForMissingCredential")
        assertTrue("lastUnlockBaseline = AppLockBaseline.Expired" in expire)
        assertTrue("persistTimestamp(AppLockBaseline.Expired)" in expire)
        assertTrue("clearLock()" in expire)
        assertTrue("resumeForegroundWork()" in expire)
        val deferred = controller.functionBody("deferForegroundDecision")
        assertTrue("shouldShowAt(lastUnlock, nowMillis, postIoElapsedRealtime)" in deferred)
        assertTrue("shouldShowAt(lastUnlock, postIoNowMillis, postIoElapsedRealtime)" in deferred)
        val showDecision = settings.functionBody("shouldShowAppLock")
        assertTrue("lastUnlockedAtElapsedRealtime == null" in showDecision)
        val toBaseline = preferences.bracedBlockAfter("private fun Map<String, String>.toAppLockBaseline(")
        assertTrue(
            "if (!sameBoot || elapsedRealtime == null || wallMillis == null) return AppLockBaseline.Expired" in
                toBaseline,
        )
    }

    /** Keep unlock writes immediate while validating background grace off-main before publishing or persisting. */
    @Test
    fun unlockPublishesImmediatelyAndBackgroundGraceValidatesOffMainBeforePersisting() {
        val unlock = controller.functionBody("markUnlockSucceeded")
        val capture = unlock.indexOf("AppLockBaseline(nowMillis.coerceAtLeast(0L), nowElapsedRealtime)")
        val liveUpdate = unlock.indexOf("lastUnlockBaseline = baseline")
        val enqueue = unlock.indexOf("persistTimestamp(baseline)")
        assertTrue(capture >= 0 && liveUpdate > capture && enqueue > liveUpdate)
        for (name in listOf("markUnlockSucceeded", "onAppBackgrounded")) {
            val parameters = controller.substringAfter("fun $name(").substringBefore(") {")
            assertTrue(parameters.contains("nowElapsedRealtime: Long = SystemClock.elapsedRealtime()"))
        }
        val background = controller.functionBody("onAppBackgrounded")
        assertTrue(background.contains("shouldRefreshAppLockDelayBaselineOnBackground("))
        val bgCapture = background.indexOf("AppLockBaseline(nowMillis.coerceAtLeast(0L), nowElapsedRealtime)")
        val bgProbe = background.indexOf("launchBackgroundGraceProbe(capturedBaseline)")
        assertTrue(bgCapture >= 0 && bgProbe > bgCapture)
        assertFalse("onAppBackgrounded must not persist before off-main validation", "persistTimestamp(" in background)
        assertFalse("onAppBackgrounded must not mutate baseline early", "lastUnlockBaseline =" in background)
        val bgApply = controller.functionBody("applyBackgroundGraceValidation")
        val bgAvailable = bgApply.substringAfter("Available ->").substringBefore("ConfirmedUnavailable ->")
        val bgConfirmed = bgApply.substringAfter("ConfirmedUnavailable ->").substringBefore("Indeterminate ->")
        val bgIndeterminate = bgApply.substringAfter("Indeterminate ->")
        assertTrue("lastUnlockBaseline = capturedBaseline" in bgAvailable)
        assertTrue("persistTimestamp(capturedBaseline)" in bgAvailable)
        assertTrue("expireBaselineForMissingCredential()" in bgConfirmed)
        assertFalse("Indeterminate must not persist a background baseline", "persistTimestamp(" in bgIndeterminate)
        // Every lock decision also checks the boot-relative clock, so a wall-clock change cannot extend grace.
        val decision = controller.substringAfter("private fun shouldShowAt(").substringBefore("\n\n")
        assertTrue(decision.contains("lastUnlockedAtElapsedRealtime = lastUnlock.elapsedRealtimeMillis"))
        assertTrue(decision.contains("nowElapsedRealtime = nowElapsedRealtime"))
        assertTrue(appState.functionBody("setAppInForeground").contains("appLock.onAppBackgrounded()"))
    }
}
