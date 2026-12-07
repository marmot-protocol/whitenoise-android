package dev.ipf.whitenoise.android.notifications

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
