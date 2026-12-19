package dev.ipf.whitenoise.android.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A resolved channel decides two things apart: whether its post may hold the account's audible alert, and whether its
 * card is written silently. A soundless channel gives up the first and keeps its heads-up banner.
 */
class ResolvedPostChannelTest {
    private val budget = NotificationAlertBudget(NotificationCatchUpWindow(clock = { 0L }))

    /** A live first post's claim on the ring. */
    private fun ring() =
        budget.reserve(nowMs = 1_000L, isMention = false, accountRef = "account").also {
            assertEquals(NotificationAlertDecision.Alert, it.decision)
        }

    /**
     * A channel with no sound and no vibration above low importance hands the ring back and gives the write no
     * claim, so the card is not treated as superseded and built silent.
     */
    @Test
    fun aSoundlessChannelReleasesTheRingButIsNotWrittenSilently() {
        val held = ring()
        val channel = ResolvedPostChannel("dm", quiet = false, soundless = true).releasingRingWhenQuiet(held)
        assertFalse(held.stillHoldsTheRing())
        assertNull(channel.heldRing(held))
        assertFalse(channel.quiet)
    }

    /** A channel the user lowered hands the ring back and is written silently. */
    @Test
    fun aLoweredChannelReleasesTheRing() {
        val held = ring()
        val channel = ResolvedPostChannel("dm", quiet = true).releasingRingWhenQuiet(held)
        assertFalse(held.stillHoldsTheRing())
        assertNull(channel.heldRing(held))
        assertTrue(channel.quiet)
    }

    /** A channel that makes noise keeps the claim for its write. */
    @Test
    fun aSoundingChannelKeepsTheRing() {
        val held = ring()
        val channel = ResolvedPostChannel("dm", quiet = false).releasingRingWhenQuiet(held)
        assertTrue(held.stillHoldsTheRing())
        assertSame(held, channel.heldRing(held))
    }
}
