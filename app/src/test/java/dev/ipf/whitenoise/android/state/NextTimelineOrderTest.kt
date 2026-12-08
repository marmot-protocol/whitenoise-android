package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class NextTimelineOrderTest {
    @Test
    fun emptyStartsAtOne() {
        assertEquals(1uL, nextTimelineOrder(emptySequence(), emptySequence()))
    }

    @Test
    fun onePastThePublishedMax() {
        assertEquals(6uL, nextTimelineOrder(sequenceOf(3uL, 5uL), emptySequence()))
    }

    @Test
    fun onePastAPendingOnlyMax() {
        assertEquals(4uL, nextTimelineOrder(emptySequence(), sequenceOf(3uL)))
    }

    /** A queued optimistic item at 6 over a stale published 5 must push the next order to 7. */
    @Test
    fun inFlightOptimisticItemsAvoidBackToBackCollision() {
        assertEquals(7uL, nextTimelineOrder(sequenceOf(5uL), sequenceOf(6uL)))
    }

    /** A retry keeps the timeline order the message was already given. */
    @Test
    fun retryReusesStoredOrderWhenSet() {
        assertEquals(42uL, retriedTimelineOrder(42uL) { error("should not be called") })
    }

    /** 0uL is the unset sentinel; only then is a fresh order minted (regression for #101). */
    @Test
    fun retryFallsBackToFreshOrderWhenOrderIsUnsetSentinel() {
        assertEquals(7uL, retriedTimelineOrder(0uL) { 7uL })
    }

    /** [withRecordedAtOverride] rewrites only `recordedAt` and keeps `receivedAt` as the arrival time. */
    @Test
    fun recordedAtOverrideRewritesRecordedAtAndNothingElse() {
        val record = overrideRecord(recordedAt = 100uL)
        val overridden = record.withRecordedAtOverride(42uL)
        assertEquals(42uL, overridden.recordedAt)
        assertEquals(record.copy(recordedAt = 42uL), overridden)
        assertEquals(100uL, overridden.receivedAt)
    }

    /** Without a recorded-at override the record comes back as the same instance. */
    @Test
    fun nullRecordedAtOverrideReturnsTheRecordUnchanged() {
        val record = overrideRecord(recordedAt = 100uL)
        assertSame(record, record.withRecordedAtOverride(null))
    }

    private fun overrideRecord(recordedAt: ULong): AppMessageRecordFfi =
        stateBMessageRecord().copy(
            messageIdHex = "message-1",
            groupIdHex = "group",
            sender = "alice",
            plaintext = "hello",
            recordedAt = recordedAt,
            receivedAt = recordedAt,
        )
}
