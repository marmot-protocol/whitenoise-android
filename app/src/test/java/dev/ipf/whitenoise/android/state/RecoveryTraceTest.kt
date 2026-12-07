package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.diagnostics.PerformanceTrigger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryTraceTest {
    /** Ensures catch-up trace names cannot contain account, relay, or message data. */
    @Test
    fun everyCatchUpTriggerMapsToOneFixedPrivacySafeSection() {
        val expected =
            mapOf(
                PerformanceTrigger.FOREGROUND to "WhiteNoise.recovery.catchUp.foreground",
                PerformanceTrigger.NETWORK_RECONNECT to "WhiteNoise.recovery.catchUp.network-reconnect",
                PerformanceTrigger.PUSH_WAKE to "WhiteNoise.recovery.catchUp.push-wake",
                PerformanceTrigger.CHAT_LIST_READINESS to "WhiteNoise.recovery.catchUp.chat-list-readiness",
                PerformanceTrigger.EXPLICIT to "WhiteNoise.recovery.catchUp.explicit",
            )

        assertEquals(expected, PerformanceTrigger.entries.associateWith(RecoveryTraceSection::catchUp))
        assertTrue(expected.values.all { it.matches(Regex("WhiteNoise\\.recovery\\.[A-Za-z.-]+")) })
    }

    /** Keeps the remaining recovery trace sections fixed and free of runtime identifiers. */
    @Test
    fun nonCatchUpResourceSectionsAreFixed() {
        assertEquals(
            "WhiteNoise.recovery.network-attempt",
            RecoveryTraceSection.NETWORK_RECOVERY_ATTEMPT,
        )
        assertEquals(
            "WhiteNoise.recovery.push-wake-lock",
            RecoveryTraceSection.PUSH_WAKE_LOCK,
        )
    }

    /** Prevents timeout and cleanup paths from ending the same async trace twice. */
    @Test
    fun timeoutAndFinallyCannotCloseTheSameSliceTwice() {
        val token = RecoveryTraceToken("WhiteNoise.recovery.push-wake-lock", 1)

        assertTrue(token.claimEnd())
        assertFalse(token.claimEnd())
    }

    /** Verifies unavailable platform tracing never prevents the recovery operation from running. */
    @Test
    fun unavailablePlatformTracingNeverBlocksRecoveryWork() =
        runBlocking {
            var ran = false

            val result =
                RecoveryTrace.catchUp(PerformanceTrigger.EXPLICIT) {
                    ran = true
                    "completed"
                }

            assertTrue(ran)
            assertEquals("completed", result)
        }
}
