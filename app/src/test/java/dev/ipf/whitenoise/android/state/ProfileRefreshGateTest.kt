package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileRefreshGateTest {
    private val gate = ProfileRefreshGate(retryCooldownMillis = 1_000L)

    /** A late failure must preserve the new account's full hydrated cooldown for the same profile. */
    @Test
    fun previousOwnerFailureCannotShortenHydratedCooldown() {
        val first = ProfileRefreshOwner("a", 1L)
        val second = ProfileRefreshOwner("b", 2L)
        var active = first
        val refreshes = ProfileRefreshPolicy.createGate { it == active }
        assertTrue(refreshes.tryStart("peer", 0L, first))
        active = second
        assertTrue(refreshes.tryStart("peer", 1L, second))
        refreshes.finish("peer", 2L, hydrated = true, owner = second)
        refreshes.finish("peer", 3L, failed = true, owner = first)

        assertFalse(refreshes.tryStart("peer", 3L + 120_000L, second))
        assertTrue(refreshes.tryStart("peer", 2L + 1_800_000L, second))
    }

    /** A stale miss releases its reservation without counting toward the next owner's backoff. */
    @Test
    fun staleMissLeavesFirstRetryAtTwoMinutes() {
        val first = ProfileRefreshOwner("a", 1L)
        val second = ProfileRefreshOwner("b", 2L)
        var active = first
        val refreshes = ProfileRefreshPolicy.createGate { it == active }
        assertTrue(refreshes.tryStart("peer", 0L, first))
        active = second
        refreshes.finish("peer", 1L, owner = first)

        assertTrue(refreshes.tryStart("peer", 2L, second))
        refreshes.finish("peer", 3L, owner = second)
        assertTrue(refreshes.tryStart("peer", 3L + 120_000L, second))
        assertTrue(refreshes.tryStart("peer", 3L + 120_000L, first))
    }

    @Test
    fun concurrentRefreshIsDeduplicated() {
        assertTrue(gate.tryStart("alice", nowMillis = 100L))
        assertFalse(gate.tryStart("alice", nowMillis = 100L))
    }

    @Test
    fun passiveRetryWaitsForCooldownAfterCompletion() {
        assertTrue(gate.tryStart("alice", nowMillis = 100L))
        gate.finish("alice", nowMillis = 200L)
        assertFalse(gate.tryStart("alice", nowMillis = 1_199L))
        assertTrue(gate.tryStart("alice", nowMillis = 1_200L))
    }

    @Test
    fun accountsAreThrottledIndependently() {
        assertTrue(gate.tryStart("alice", nowMillis = 100L))
        gate.finish("alice", nowMillis = 200L)
        assertTrue(gate.tryStart("bob", nowMillis = 201L))
    }

    @Test
    fun expiredCooldownEntriesAreEvictedLazily() {
        assertTrue(gate.tryStart("alice", nowMillis = 100L))
        gate.finish("alice", nowMillis = 200L)
        assertEquals(1, gate.retainedCooldownCount())
        assertTrue(gate.tryStart("bob", nowMillis = 1_200L))
        assertEquals(0, gate.retainedCooldownCount())
    }

    @Test
    fun quiescentGatePrunesExpiredCooldownsOnFinish() {
        // #230: finish() sweeps elapsed cooldowns so a burst of senders retains only live entries.
        gate.finish("alice", nowMillis = 100L) // cooldown until 1_100L
        gate.finish("bob", nowMillis = 100L) // cooldown until 1_100L
        assertEquals(2, gate.retainedCooldownCount())

        // carol's finish sweeps alice's and bob's elapsed entries without a tryStart.
        gate.finish("carol", nowMillis = 2_000L)
        assertEquals(1, gate.retainedCooldownCount())
    }
}
