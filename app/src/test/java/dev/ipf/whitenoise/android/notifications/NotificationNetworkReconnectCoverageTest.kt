package dev.ipf.whitenoise.android.notifications

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.propertyInitializerCall
import dev.ipf.whitenoise.android.state.AccountCatchUpOutcome
import dev.ipf.whitenoise.android.state.AccountCatchUpResult
import dev.ipf.whitenoise.android.state.NotificationJobSlot
import dev.ipf.whitenoise.android.state.awaitActiveNotificationReceiver
import dev.ipf.whitenoise.android.state.runNotificationReconnectOnNetworkRestore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class NotificationNetworkReconnectCoverageTest {
    /** Initial online discovery seeds state without manufacturing a recovery edge. */
    @Test
    fun initialNetworkSeedEstablishesBaselineWithoutReconnect() {
        val listener = networkConnectivitySource().readText().functionBody("registerActiveNetworkListener")
        val seed = listener.substringBefore("cm.registerDefaultNetworkCallback")

        assertTrue(
            "the one-shot seed must establish the current availability baseline directly",
            "hasActiveNetworkSnapshot = activeDefaultNetwork.seed(network?.networkHandle)" in seed,
        )
        assertFalse(
            "an initially online process must not be mistaken for an offline -> online transition",
            "noteActiveNetworkSnapshot(" in seed,
        )
        assertTrue(
            "an armed push catch-up must still drain when the initial snapshot is online",
            "if (network != null) host.schedulePendingPushWakeCatchUpDrain()" in seed,
        )
        val drainOverride = "override fun schedulePendingPushWakeCatchUpDrain() = "
        assertTrue(
            "the connectivity host must route catch-up scheduling to push-wake recovery",
            "${drainOverride}pushWakeRecovery.schedulePendingPushWakeCatchUpDrain()" in appStateSource().readText(),
        )
    }

    /** Availability without capabilities clears transport details until Android supplies them. */
    @Test
    fun networkAvailableWithoutCapabilitiesClearsStaleTransportTypes() {
        val networkSnapshot = networkConnectivitySource().readText().functionBody("noteActiveNetworkSnapshot")

        assertTrue(
            "onAvailable must conservatively block auto-download until the new network capabilities arrive",
            "activeNetworkTypesSnapshot = networkTypes ?: emptySet()" in networkSnapshot,
        )
    }

    /** Offline backlog reaches the active receiver without depending on a push-wake marker. */
    @Test
    fun offlineToOnlineRecoveryPostsMissedNotificationWithoutPushWakeMarker() =
        runTest {
            val passiveReceiver = PassiveNotificationBroadcastFake(this)
            passiveReceiver.startInitialListener()
            val recoverySteps = mutableListOf<String>()

            try {
                runNotificationReconnectOnNetworkRestore(
                    wakeDurableOutbound = { recoverySteps += "wake-outbound" },
                    ensureNotificationReceiverActive = { passiveReceiver.ensureReceiverForReconnect() },
                    catchUpAccounts = {
                        recoverySteps += "catch-up"
                        passiveReceiver.emitRelayBacklog("offline-window-message")
                        AccountCatchUpResult(AccountCatchUpOutcome.Succeeded)
                    },
                )

                assertEquals(listOf("wake-outbound", "catch-up"), recoverySteps)
                assertEquals(
                    "relay backlog must be posted only after the receiver is active",
                    listOf("offline-window-message"),
                    passiveReceiver.postedNotifications,
                )
                assertTrue(
                    "catch-up must not run before the receiver is listening",
                    passiveReceiver.catchUpStartedAfterReceiver,
                )
            } finally {
                passiveReceiver.close()
            }
        }

    /** Receiver setup failure prevents inbound catch-up while leaving outbound wake independent. */
    @Test
    fun offlineToOnlineRecoverySkipsCatchUpWhenReceiverCannotBeEstablished() =
        runTest {
            var outboundWakeRan = false
            var catchUpRan = false

            runNotificationReconnectOnNetworkRestore(
                wakeDurableOutbound = { outboundWakeRan = true },
                ensureNotificationReceiverActive = { false },
                catchUpAccounts = {
                    catchUpRan = true
                    AccountCatchUpResult(AccountCatchUpOutcome.Succeeded)
                },
            )

            assertTrue("durable outbound recovery must not depend on the receiver", outboundWakeRan)
            assertFalse("catch-up must not run without a confirmed receiver", catchUpRan)
        }

    /** Pins validated-edge ordering across the Android bridge and isolated coordinator. */
    @Suppress("CyclomaticComplexMethod", "LongMethod") // One source-ordering contract is clearer together.
    @Test
    fun offlineToOnlineTransitionReconnectsNotificationRuntimeWithoutPushWakeMarker() {
        val appState = appStateSource().readText()
        val notificationContent = notificationContentSource().readText()
        val networkConnectivity = networkConnectivitySource().readText()
        val networkListener = networkConnectivity.functionBody("registerActiveNetworkListener")
        val networkSnapshot = networkConnectivity.functionBody("noteActiveNetworkSnapshot")
        val validatedListener = networkConnectivity.functionBody("registerValidatedInternetListener")
        val usableRecovery = networkConnectivity.functionBody("noteUsableValidatedInternetSnapshot")
        val restoringOverride = "override fun onUsableInternetRestoring() ="
        val restoredOverride = "override fun onUsableInternetRestored(generation: Long) ="
        val recovery = notificationNetworkRecoverySource().readText()
        val noteRecovery = recovery.functionBody("noteNetworkRestored")
        val reconnect = recovery.functionBody("schedule")
        val resume = recovery.functionBody("resumeIfPending")
        val runnable = recovery.functionBody("hasRunnableRequest")
        val attempt = recovery.functionBody("runAttempt")
        val bridge = appState.propertyInitializerCall("notificationNetworkRecovery")
        val receiver = appState.functionBody("ensureNotificationReceiverForNetworkReconnect")
        val listenerLoop = notificationContent.functionBody("runNotificationListenerLoop")

        assertTrue(
            "connectivity callbacks must funnel through the shared snapshot helper",
            "noteActiveNetworkSnapshot(" in networkListener,
        )
        assertTrue(
            "both callback streams must feed the aggregate usable-internet edge",
            "noteUsableValidatedInternetSnapshot()" in networkSnapshot &&
                "noteUsableValidatedInternetSnapshot()" in validatedListener,
        )
        assertTrue(
            "only validated aggregate recovery may wake pending sends and schedule reconnect",
            "if (!recovery.restored) return" in usableRecovery &&
                "validatedConnectivityRecoveryGenerationMutable.update" in usableRecovery &&
                "host.onUsableInternetRestored(" in usableRecovery &&
                "$restoredOverride notificationNetworkRecovery.noteNetworkRestored(generation)" in appState,
        )
        val restoredEdge =
            listOf(
                "host.onUsableInternetRestoring()",
                "AvatarLoadRecovery.onNetworkRestored()",
                "validatedConnectivityRecoveryGenerationMutable.update",
                "host.onUsableInternetRestored(",
            ).map(usableRecovery::indexOf)
        assertTrue(
            "the restored edge must resume push-wake, recover avatars, then publish the new generation",
            restoredEdge.none { it < 0 } &&
                restoredEdge == restoredEdge.sorted() &&
                "$restoringOverride pushWakeRecovery.resumePushWakeEpisodeFromLifecycle()" in appState,
        )
        assertTrue(
            "notification reconnect must reuse the current listener and await its shared receiver state",
            "awaitNotificationReceiverForStartupWithin(" in receiver &&
                "notificationJob.cancelAndJoin()" !in receiver,
        )
        assertTrue(
            "a reconnect wake during subscribe failure or cleanup must skip the pending backoff",
            listenerLoop.indexOf("val retryWakeGeneration") in 0 until
                listenerLoop.indexOf("notificationSubscriber(marmot)") &&
                "awaitNotificationRetryWindow(notificationReceiverRetryWake, retryWakeGeneration" in listenerLoop,
        )
        assertTrue(
            "notification reconnect must wake durable outbound work before catch-up",
            "wakeDurableOutbound =" in attempt &&
                "ensureNotificationReceiverActive =" in attempt &&
                "catchUpAccounts =" in attempt &&
                "notifyConnectivityRestored()" in bridge &&
                "ensureNotificationReceiverForNetworkReconnect" in bridge &&
                "catchUpAccounts = { pushWakeRecovery.catchUpAfterNetworkReconnect() }" in bridge &&
                Regex(
                    """catchUpAfterObservedPushWake\(\s*""" +
                        """pendingGeneration\s*=\s*pendingGeneration,\s*""" +
                        """trigger\s*=\s*PerformanceTrigger\.NETWORK_RECONNECT,\s*\)""",
                ).containsMatchIn(pushWakeRecoverySource().readText().functionBody("catchUpAfterNetworkReconnect")) &&
                "PerformancePhase.NOTIFICATION_RECEIVER_RETRY" in attempt &&
                "PerformancePhase.ACCOUNT_CATCH_UP_RETRY" in attempt &&
                "pushWakeCatchUpPending()" !in bridge,
        )
        assertTrue(
            "bootstrap failure must not imply a receiver is ready for reconnect catch-up",
            "if (!bootstrapCompleted) bootstrap()" in receiver &&
                "if (!bootstrapCompleted || networkNotificationRecoverySuppressed) return false" in receiver,
        )
        assertTrue(
            "reconnect requests must be coalesced while in flight",
            "requestedGeneration.accumulateAndGet" in noteRecovery &&
                "job.startIfInactive" in reconnect &&
                "drainNotificationNetworkRecovery" in reconnect,
        )
        assertTrue(
            "lifecycle resume and job completion must not reopen an exhausted recovery circuit",
            "hasRunnableRequest()" in resume &&
                "resumeIfPending()" in reconnect.substringAfter("invokeOnCompletion") &&
                "requested > completedGeneration.get()" in runnable &&
                "requested > exhaustedGeneration.get()" in runnable,
        )
    }

    /** Pins the shorter reconnect wait without weakening normal startup readiness. */
    @Test
    fun reconnectReceiverBudgetIsThreeSecondsWhileStartupRemainsFiveSeconds() {
        val appState = appStateSource().readText()
        val reconnect = appState.functionBody("ensureNotificationReceiverForNetworkReconnect")
        val startup = appState.functionBody("completeReceiverGatedStartup")
        val resumedStartup = appState.functionBody("resumeCompletedBootstrap")
        // Skip the one-line PushWakeRecoveryHost forwarder and pin the class-level implementation.
        val runtimeStart =
            appState
                .substring(appState.indexOf("\n    suspend fun ensureNotificationRuntimeStarted("))
                .functionBody("ensureNotificationRuntimeStarted")

        assertTrue(
            "the reconnect receiver wait must be capped at three seconds",
            "NOTIFICATION_NETWORK_RECOVERY_RECEIVER_TIMEOUT_MILLIS = 3_000L" in appState &&
                "minOf(" in reconnect &&
                "notificationReceiverTimeoutMillis()" in reconnect &&
                "NOTIFICATION_NETWORK_RECOVERY_RECEIVER_TIMEOUT_MILLIS" in reconnect,
        )
        assertTrue(
            "ordinary startup paths must retain the injected five-second budget",
            "NOTIFICATION_STARTUP_RECEIVER_TIMEOUT_MILLIS = 5_000L" in appState &&
                listOf(startup, resumedStartup, runtimeStart).all { body ->
                    "notificationReceiverTimeoutMillis()" in body &&
                        "NOTIFICATION_NETWORK_RECOVERY_RECEIVER_TIMEOUT_MILLIS" !in body
                },
        )
    }

    /** Foreground catch-up must not replay the transport wake owned by network recovery. */
    @Test
    fun foregroundCatchUpUsesSharedCoordinatorWithoutAnotherConnectivityWake() {
        val body = pushWakeRecoverySource().readText().functionBody("catchUpAfterForegroundActivation")

        assertTrue(
            "foreground recovery must share catch-up without sending another transport wake",
            Regex(
                """catchUpAfterObservedPushWake\(\s*""" +
                    """pendingGeneration\s*=\s*pendingGeneration,\s*""" +
                    """trigger\s*=\s*PerformanceTrigger\.FOREGROUND,\s*\)""",
            ).containsMatchIn(body) &&
                "notifyConnectivityRestored()" !in body,
        )
    }

    /**
     * Pins teardown ordering so recovery cannot reinstall work across a wipe.
     * One source-ordering scenario is clearer as a single regression contract.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    @Test
    fun accountTeardownCancelsReconnectOwnersBeforeTheListener() {
        val appState = appStateSource().readText()
        val notificationContent = notificationContentSource().readText()
        val prepare = appState.functionBody("prepareForDestructiveAccountWipe")
        val restore = appState.functionBody("restoreAfterFailedDestructiveAccountWipe")
        val teardown = appState.functionBody("stopNotificationListenerForAccountTeardown")
        val session = File(appStateSource().parentFile, "AppAccountSessionCoordinator.kt").readText()
        val sessionTeardown = session.substringAfter("suspend fun stopListenersForAccountTeardown()")
        val sessionBindings =
            appState
                .substringAfter("internal val accountSession by lazy {")
                .substringBefore("internal val pushWakeRecovery")
        val teardownBindings = appState.propertyInitializerCall("runtimeListenerTeardownOwner")
        val teardownOwner =
            File(appStateSource().parentFile, "AppRuntimeListenerTeardownOwner.kt")
                .readText()
                .functionBody("stopForAccountTeardown")
        val wipe = appState.functionBody("finishRevokedAccountWipe")
        val recovery = notificationNetworkRecoverySource().readText()
        val reconnect = recovery.functionBody("schedule")
        val bridge = appState.propertyInitializerCall("notificationNetworkRecovery")
        val pendingPushDrain = pushWakeRecoverySource().readText().functionBody("schedulePendingPushWakeCatchUpDrain")

        assertTrue(
            "failed-wipe recovery must remember every notification runtime owner",
            "backgroundConnectionEnabled" in prepare &&
                "notificationJob.isActive()" in prepare &&
                "notificationNetworkRecovery.isActive()" in prepare &&
                "pushWakeRecovery.isDrainActive()" in prepare,
        )
        assertTrue(
            "teardown must cancel producers before they can reinstall the notification listener",
            "accountSession.stopListenersForAccountTeardown()" in teardown &&
                "listenerTeardown().stopForAccountTeardown()" in sessionTeardown &&
                "listenerTeardown = { runtimeListenerTeardownOwner }" in sessionBindings &&
                "cancelNetworkRecovery = { notificationNetworkRecovery.cancelAndJoin() }" in teardownBindings &&
                "cancelPushWakeDrain = { pushWakeRecovery.cancelDrainAndJoin() }" in teardownBindings &&
                "cancelListener = { notificationJob.cancelAndJoin() }" in teardownBindings &&
                teardownOwner.indexOf("cancelNetworkRecovery()") in 0 until
                teardownOwner.indexOf("cancelPushWakeDrain()") &&
                teardownOwner.indexOf("cancelPushWakeDrain()") <
                teardownOwner.indexOf("cancelListener()"),
        )
        assertTrue(
            "teardown must suppress connectivity callbacks before it suspends to drain controllers",
            prepare.indexOf("networkNotificationRecoverySuppressed = true") in 0 until
                prepare.indexOf("AccountSessionTeardown("),
        )
        val publicWipe = appState.functionBody("signOutAndWipeActiveAccount")
        assertTrue(
            "setup cleanup may need the lifetime for its preview, so it drains before the wipe takes it",
            publicWipe.indexOf("accountSetup.close()") in 0 until publicWipe.indexOf("withAccountLifetime"),
        )
        assertTrue(
            "destructive teardown must invalidate captured service retries before suppression or suspension",
            prepare.indexOf("notificationRuntimeRecovery.advance()") in 0 until
                prepare.indexOf("networkNotificationRecoverySuppressed = true"),
        )
        assertTrue(
            "service retries must require both an unchanged wipe generation and active recovery",
            Regex(
                """fun\s+notificationRuntimeRecoveryAllowed\(generation:\s*Long\):\s*Boolean\s*=\s*""" +
                    """!networkNotificationRecoverySuppressed\s*&&\s*""" +
                    """notificationRuntimeRecovery\.isCurrent\(generation\)""",
            ).containsMatchIn(appState),
        )
        assertTrue(
            "connectivity callbacks must not reinstall notification work during account teardown",
            "!networkNotificationRecoverySuppressed && hasValidatedInternet()" in bridge &&
                "if (!shouldContinue()) return" in reconnect &&
                "if (!shouldContinue()) return@launch" in reconnect &&
                "networkNotificationRecoverySuppressed ||" in pendingPushDrain,
        )
        assertTrue(
            "failed and successful wipes must release reconnect suppression before listener restart",
            restore.indexOf("networkNotificationRecoverySuppressed = false") in 0 until
                restore.indexOf("startNotificationListener()") &&
                wipe.indexOf("networkNotificationRecoverySuppressed = false") in 0 until
                wipe.lastIndexOf("startNotificationListener()"),
        )
        assertTrue(
            "the wipe must clear reconnect suppression in a finally backstop so a throw cannot latch it",
            wipe.indexOf("prepareForDestructiveAccountWipe(wipedRef)") > wipe.indexOf("try {") &&
                wipe.indexOf("prepareForDestructiveAccountWipe(wipedRef)") < wipe.lastIndexOf("} finally {") &&
                wipe.lastIndexOf("networkNotificationRecoverySuppressed = false") > wipe.lastIndexOf("} finally {"),
        )
        val enrichment =
            notificationContent
                .substringAfter("private suspend fun WhiteNoiseAppState.enrichPostedNotificationUpdate")
                .substringBefore("private suspend fun WhiteNoiseAppState.postNotificationContentCorrection")
        val latePost = notificationContent.functionBody("postNotificationLateCorrection")
        val eligibility =
            notificationContentSource().resolveSibling("AppStateNotificationPostEligibility.kt").readText()
        val notificationGates =
            eligibility
                .substringAfter("internal fun WhiteNoiseAppState.isNotificationGenerationPostAllowed")
                .substringBefore("internal fun WhiteNoiseAppState.isNotificationEnrichmentAllowed")
        val epochEnrichmentGate =
            eligibility
                .substringAfter("internal fun WhiteNoiseAppState.isNotificationEnrichmentAllowed")
                .substringBefore("/**")
        val capturedEnrichmentGate =
            Regex(
                """internal fun WhiteNoiseAppState\.isNotificationEnrichmentAllowed\(""" +
                    """\s*update: NotificationUpdateFfi,\s*""" +
                    """firstPost: NotificationFirstPost,\s*\): Boolean =([\s\S]*?)\n\s*/\*\*""",
            ).find(eligibility)?.groupValues?.get(1).orEmpty()
        assertTrue(
            "a wipe that starts during notification enrichment must block the final presenter write",
            "isNotificationEnrichmentAllowed(candidate, firstPost)" in enrichment &&
                "isNotificationEnrichmentAllowed(candidate, firstPost)" in latePost &&
                "isQueuedReactionQuoteCurrent(update, firstPost)" in capturedEnrichmentGate &&
                "isNotificationEnrichmentAllowed(" in capturedEnrichmentGate &&
                "firstPost.epoch" in capturedEnrichmentGate &&
                "firstPost.accountCacheEpoch" in capturedEnrichmentGate &&
                "firstPost.engineMuted" in capturedEnrichmentGate &&
                "isNotificationGenerationPostAllowed(" in epochEnrichmentGate &&
                "!networkNotificationRecoverySuppressed" in notificationGates,
        )
    }

    private fun networkConnectivitySource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/AppNetworkConnectivity.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/AppNetworkConnectivity.kt"),
        ).firstOrNull { it.exists() }
            ?: error("Missing AppNetworkConnectivity.kt source file")

    private fun appStateSource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/AppState.kt"),
        ).firstOrNull { it.exists() }
            ?: error("Missing AppState.kt source file")

    private fun notificationContentSource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/AppStateNotificationContent.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/AppStateNotificationContent.kt"),
        ).firstOrNull { it.exists() }
            ?: error("Missing AppStateNotificationContent.kt source file")

    private fun pushWakeRecoverySource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/PushWakeRecoveryController.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/PushWakeRecoveryController.kt"),
        ).firstOrNull { it.exists() }
            ?: error("Missing PushWakeRecoveryController.kt source file")

    /** Locates the isolated reconnect coordinator source for structural contracts. */
    private fun notificationNetworkRecoverySource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/NotificationNetworkRecovery.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/NotificationNetworkRecovery.kt"),
        ).firstOrNull { it.exists() }
            ?: error("Missing NotificationNetworkRecovery.kt source file")

    /**
     * Models [subscribeNotifications] at the pinned MDK revision: passive broadcast
     * with no replay — events emitted while no subscriber is attached are lost.
     */
    private class PassiveNotificationBroadcastFake(
        private val scope: CoroutineScope,
    ) {
        private val slot = NotificationJobSlot()
        private var subscriberCount = 0
        val postedNotifications = mutableListOf<String>()
        var catchUpStartedAfterReceiver = false
            private set

        fun startInitialListener() {
            slot.startIfInactive {
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    subscriberCount += 1
                    try {
                        awaitCancellation()
                    } finally {
                        subscriberCount -= 1
                    }
                }
            }
        }

        suspend fun ensureReceiverForReconnect(): Boolean {
            val listenerJob =
                slot.currentOrStart {
                    error("the already-active passive receiver should be reused")
                } ?: return false
            return awaitActiveNotificationReceiver(
                isReceiverActive = { subscriberCount > 0 },
                listenerJob = listenerJob,
                awaitReceiverActive = { error("an active receiver must not suspend for readiness") },
            )
        }

        fun emitRelayBacklog(message: String) {
            catchUpStartedAfterReceiver = subscriberCount > 0
            if (subscriberCount > 0) {
                postedNotifications += message
            }
        }

        suspend fun close() {
            slot.cancelAndJoin()
        }
    }
}
