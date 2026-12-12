package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.notifications.NotificationReactionSendOutcome
import dev.ipf.whitenoise.android.notifications.NotificationReplySendOutcome
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #294 / PR #299: connect-phase failures are retryable; post-send, ambiguous and terminal failures are not. */
class TransientRelaySendErrorTest {
    @Test
    fun connectRelayTimedOutIsTransient() {
        assertTrue(isTransientRelaySendError(RuntimeException("connect relay timed out")))
    }

    @Test
    fun connectRelayFailureFromMdkIsTransient() {
        assertTrue(isTransientRelaySendError(MarmotKitException.Publish("connect relay failed")))
    }

    @Test
    fun mixedConnectAndPostSendFailuresAreNotTransient() {
        listOf(
            "connect relay failed; send event failed",
            "connect relay timed out; send event timed out",
            "relay did not acknowledge event; connect relay failed",
            "relay rejected event (blocked); connect relay failed",
            "connect relay failed; publish timed out after 30s: accepted 0 of required 2",
            "connect relay failed; insufficient publish acknowledgements: accepted 0 of required 2",
            "connect relay failed; connection reset by peer",
        ).forEach { reason -> assertFalse(reason, isTransientRelaySendError(MarmotKitException.Publish(reason))) }
    }

    @Test
    fun connectionRefusedIsTransientButUnqualifiedResetIsAmbiguous() {
        assertTrue(isTransientRelaySendError(RuntimeException("Connection refused")))
        val reset = RuntimeException("connection reset by peer")
        assertFalse(isTransientRelaySendError(reset))
        assertTrue(isAmbiguousRelayDeliveryError(reset))
    }

    @Test
    fun noRelayEndpointsIsTransient() {
        assertTrue(isTransientRelaySendError(RuntimeException("directory fetch: no relay endpoints")))
    }

    @Test
    fun classifierWalksTheCauseChain() {
        val nested = RuntimeException("publish failed", IllegalStateException("connect relay timed out"))
        assertTrue(isTransientRelaySendError(nested))
    }

    @Test
    fun sendEventTimedOutIsNotTransient() {
        assertFalse(isTransientRelaySendError(RuntimeException("send event timed out")))
    }

    @Test
    fun publishTimedOutIsNotTransient() {
        val zero = RuntimeException("publish timed out after 30s: accepted 0 of required 1")
        val one = RuntimeException("publish timed out after 30s: accepted 1 of required 2")
        assertFalse(isTransientRelaySendError(zero))
        assertFalse(isTransientRelaySendError(one))
    }

    @Test
    fun insufficientAcknowledgementsIsNotTransient() {
        val error = RuntimeException("insufficient publish acknowledgements: accepted 1 of required 2")
        assertFalse(isTransientRelaySendError(error))
    }

    @Test
    fun relayDidNotAcknowledgeIsNotTransient() {
        assertFalse(isTransientRelaySendError(RuntimeException("relay did not acknowledge event")))
    }

    @Test
    fun transportClosedIsNotTransient() {
        class TransportClosed : Exception()
        assertFalse(isTransientRelaySendError(TransportClosed()))
    }

    @Test
    fun postPublishFailuresAreAmbiguousButExplicitRejectionIsTerminal() {
        listOf(
            MarmotKitException.Publish("send event failed"),
            MarmotKitException.Publish("send event timed out"),
            MarmotKitException.Publish("relay did not acknowledge event"),
            MarmotKitException.Publish("publish timed out after 30s: accepted 1 of required 2"),
            MarmotKitException.Publish("insufficient publish acknowledgements: accepted 0 of required 1"),
            MarmotKitException.Publish("connection reset by peer"),
            MarmotKitException.TransportClosed(),
        ).forEach { assertTrue(isAmbiguousRelayDeliveryError(it)) }
        assertFalse(isAmbiguousRelayDeliveryError(MarmotKitException.Publish("relay rejected event")))
        assertFalse(isAmbiguousRelayDeliveryError(MarmotKitException.Publish("connect relay failed")))
    }

    @Test
    fun runtimeStoppingIsNotTransient() {
        class RuntimeStopping : Exception()
        assertFalse(isTransientRelaySendError(RuntimeStopping()))
    }

    @Test
    fun terminalLogicErrorsAreNotTransient() {
        assertFalse(isTransientRelaySendError(RuntimeException("groupIdHex=abc123")))
        assertFalse(isTransientRelaySendError(IllegalArgumentException("details=bad input")))
        assertFalse(isTransientRelaySendError(RuntimeException("unexpected boom")))
    }

    @Test
    fun notificationReplyOutcomeTreatsConnectGapAsRetryable() =
        assertEquals(
            NotificationReplySendOutcome.RetryableFailure,
            notificationReplySendFailureOutcome(MarmotKitException.Publish("connect relay failed")),
        )

    @Test
    fun notificationReplyOutcomeTreatsUnknownGroupAsNonRetryable() =
        assertEquals(
            NotificationReplySendOutcome.NonRetryableFailure,
            notificationReplySendFailureOutcome(MarmotKitException.UnknownGroup("abc123")),
        )

    @Test
    fun notificationReactionOutcomeRetriesOnlyProvenConnectGaps() {
        assertEquals(
            NotificationReactionSendOutcome.RetryableFailure,
            notificationReactionSendFailureOutcome(RuntimeException("connection refused")),
        )
        assertEquals(
            NotificationReactionSendOutcome.NonRetryableFailure,
            notificationReactionSendFailureOutcome(RuntimeException("send event timed out")),
        )
    }

    @Test
    fun pendingSendStartsWithAShortPositiveBackoff() = assertTrue(SEND_RETRY_BACKOFF_MS in 100L..3_000L)

    @Test
    fun pendingSendBackoffGrowsAndCaps() {
        assertEquals(SEND_RETRY_BACKOFF_MS, pendingSendRetryBackoffMs(1))
        assertEquals(SEND_RETRY_BACKOFF_MS * 2, pendingSendRetryBackoffMs(2))
        assertEquals(PENDING_SEND_RETRY_MAX_BACKOFF_MS, pendingSendRetryBackoffMs(100))
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun pendingSendRetryWakesImmediatelyOnValidatedConnectivityRecovery() =
        runTest {
            val recoveryGeneration = MutableStateFlow(0L)
            var attempts = 0
            val send =
                async {
                    retryPendingConversationSend(connectivityRecoveryGeneration = recoveryGeneration) {
                        if (++attempts == 1) throw MarmotKitException.Publish("connect relay failed")
                        "sent"
                    }
                }
            runCurrent()
            assertEquals(1, attempts)
            recoveryGeneration.value += 1
            runCurrent()
            assertEquals("sent", send.await())
            assertEquals(2, attempts)
            assertEquals("the retry timer must not advance virtual time", 0L, currentTime)
        }
}
