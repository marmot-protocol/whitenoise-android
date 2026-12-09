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

/**
 * Network-reconnect wiring in AppState that no behavior test reaches yet. The edge itself is owned by
 * AppNetworkConnectivityTest, the coordinator by NotificationNetworkRecoveryTest, the teardown order by
 * AppRuntimeListenerTeardownOwnerTest and the final-write fences by NotificationStartupOrderingTest.
 */
class NotificationNetworkReconnectCoverageTest {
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

    /** The restored edge reaches notification reconnect, which reuses the live receiver and skips a pending backoff. */
    @Test
    fun restoredEdgeReachesNotificationReconnectThroughTheLiveReceiver() {
        val appState = appStateSource().readText()
        val notificationContent = notificationContentSource().readText()
        val bridge = appState.propertyInitializerCall("notificationNetworkRecovery")
        val receiver = appState.functionBody("ensureNotificationReceiverForNetworkReconnect")
        val listenerLoop = notificationContent.functionBody("runNotificationListenerLoop")
        val restoredOverride = "override fun onUsableInternetRestored(generation: Long) ="

        assertTrue(
            "the restored edge must schedule notification reconnect with its generation",
            "$restoredOverride notificationNetworkRecovery.noteNetworkRestored(generation)" in appState,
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
            "the reconnect wakes outbound work and catches up through push-wake recovery",
            "notifyConnectivityRestored()" in bridge &&
                "ensureNotificationReceiverForNetworkReconnect" in bridge &&
                "catchUpAccounts = { pushWakeRecovery.catchUpAfterNetworkReconnect() }" in bridge,
        )
        assertTrue(
            "suppression blocks the bridge, and a failed bootstrap means no receiver for catch-up",
            "!networkNotificationRecoverySuppressed && hasValidatedInternet()" in bridge &&
                "if (!bootstrapCompleted || networkNotificationRecoverySuppressed) return false" in receiver,
        )
    }

    /**
     * Real connectivity callbacks reach the push-wake resume before the restored generation is published,
     * until a callback-driven integration test covers this bridge.
     */
    @Test
    fun usableInternetEdgeResumesPushWakeThroughTheProductionBridge() {
        val appState = appStateSource().readText()
        val networkConnectivity = networkConnectivitySource().readText()
        val networkListener = networkConnectivity.functionBody("registerActiveNetworkListener")
        val networkSnapshot = networkConnectivity.functionBody("noteActiveNetworkSnapshot")
        val validatedListener = networkConnectivity.functionBody("registerValidatedInternetListener")
        val physicalNetwork = networkConnectivity.functionBody("notePhysicalNetwork")
        val recoverySnapshot = networkConnectivity.functionBody("noteUsableValidatedInternetSnapshot")
        val usableRecovery = networkConnectivity.functionBody("publishSettledRecovery")

        assertTrue(
            "connectivity callbacks must funnel through the shared snapshot helper",
            "noteActiveNetworkSnapshot(" in networkListener,
        )
        assertTrue(
            "both callback streams must feed the aggregate usable-internet edge",
            "noteUsableValidatedInternetSnapshot()" in networkSnapshot,
        )
        assertTrue("notePhysicalNetwork(" in validatedListener)
        assertTrue("noteUsableValidatedInternetSnapshot()" in physicalNetwork)
        assertTrue(
            "recovery wakes must follow the settle delay",
            recoverySnapshot.indexOf("delay(USABLE_INTERNET_SETTLE_MILLIS)") in
                0 until recoverySnapshot.indexOf("publishSettledRecovery()"),
        )
        val restoring = usableRecovery.indexOf("host.onUsableInternetRestoring()")
        val restored = usableRecovery.indexOf("host.onUsableInternetRestored(")
        assertTrue(
            "the usable-internet edge must resume push-wake before publishing the restored generation",
            restoring >= 0 && restored > restoring,
        )
        val restoringForward =
            "override fun onUsableInternetRestoring() = pushWakeRecovery.resumePushWakeEpisodeFromLifecycle()"
        assertTrue(
            "AppState must forward the restoring edge to push-wake recovery",
            restoringForward in appState,
        )
    }

    /** The reconnect receiver wait is capped at three seconds, below the startup budget. */
    @Test
    fun reconnectReceiverWaitIsCappedAtThreeSeconds() {
        val appState = appStateSource().readText()
        val reconnect = appState.functionBody("ensureNotificationReceiverForNetworkReconnect")

        assertTrue(
            "the reconnect receiver wait must be capped at three seconds",
            "NOTIFICATION_NETWORK_RECOVERY_RECEIVER_TIMEOUT_MILLIS = 3_000L" in appState &&
                "minOf(" in reconnect &&
                "notificationReceiverTimeoutMillis()" in reconnect &&
                "NOTIFICATION_NETWORK_RECOVERY_RECEIVER_TIMEOUT_MILLIS" in reconnect,
        )
    }

    /** Foreground and reconnect catch-up acknowledge only the push-wake generation they observed. */
    @Test
    fun foregroundAndReconnectCatchUpAcknowledgeTheObservedWake() {
        val recovery = pushWakeRecoverySource().readText()
        listOf("catchUpAfterForegroundActivation", "catchUpAfterNetworkReconnect").forEach { name ->
            assertTrue(
                "$name must pass the generation it observed",
                "pendingGeneration = pendingGeneration," in recovery.functionBody(name),
            )
        }
        assertTrue(
            "the shared path acknowledges that generation",
            "acknowledgePendingPushWakeCatchUp" in recovery.functionBody("catchUpAfterObservedPushWake"),
        )
    }

    /**
     * Teardown cancels both recovery producers, a wipe invalidates captured service retries, remembers every runtime
     * owner for a failed-wipe restart, and always clears reconnect suppression.
     */
    @Test
    fun accountWipeRestartsRecoveryAndNeverLatchesSuppression() {
        val appState = appStateSource().readText()
        val prepare = appState.functionBody("prepareForDestructiveAccountWipe")
        val restore = appState.functionBody("restoreAfterFailedDestructiveAccountWipe")
        val wipe = appState.functionBody("finishRevokedAccountWipe")
        val teardownBindings = appState.propertyInitializerCall("runtimeListenerTeardownOwner")

        assertTrue(
            "teardown must cancel the reconnect and push-wake drain producers it orders",
            "cancelNetworkRecovery = { notificationNetworkRecovery.cancelAndJoin() }" in teardownBindings &&
                "cancelPushWakeDrain = { pushWakeRecovery.cancelDrainAndJoin() }" in teardownBindings,
        )
        assertTrue(
            "a wipe invalidates service retries captured before it, so they stay refused after suppression clears",
            "notificationRuntimeRecovery.advance()" in prepare &&
                Regex(
                    """fun\s+notificationRuntimeRecoveryAllowed\(generation:\s*Long\):\s*Boolean\s*=\s*""" +
                        """!networkNotificationRecoverySuppressed\s*&&\s*""" +
                        """notificationRuntimeRecovery\.isCurrent\(generation\)""",
                ).containsMatchIn(appState),
        )
        assertTrue(
            "the wipe fences retries and suppresses reconnect before it suspends to drain controllers",
            prepare.indexOf("notificationRuntimeRecovery.advance()") in 0 until
                prepare.indexOf("networkNotificationRecoverySuppressed = true") &&
                prepare.indexOf("networkNotificationRecoverySuppressed = true") <
                prepare.indexOf("AccountSessionTeardown("),
        )
        assertTrue(
            "failed-wipe recovery must remember every notification runtime owner",
            "backgroundConnectionEnabled" in prepare &&
                "notificationJob.isActive()" in prepare &&
                "notificationNetworkRecovery.isActive()" in prepare &&
                "pushWakeRecovery.isDrainActive()" in prepare,
        )
        val publicWipe = appState.functionBody("signOutAndWipeActiveAccount")
        assertTrue(
            "setup cleanup may need the lifetime for its preview, so it drains before the wipe takes it",
            publicWipe.indexOf("accountSetup.close()") in 0 until publicWipe.indexOf("withAccountLifetime"),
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
    }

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

    private fun networkConnectivitySource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/AppNetworkConnectivity.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/AppNetworkConnectivity.kt"),
        ).firstOrNull { it.exists() }
            ?: error("Missing AppNetworkConnectivity.kt source file")

    private fun pushWakeRecoverySource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/PushWakeRecoveryController.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/PushWakeRecoveryController.kt"),
        ).firstOrNull { it.exists() }
            ?: error("Missing PushWakeRecoveryController.kt source file")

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
