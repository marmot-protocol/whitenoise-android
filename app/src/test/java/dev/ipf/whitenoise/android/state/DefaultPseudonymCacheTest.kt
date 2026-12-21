package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Canonical identity seeds, bounded storage and account-lifetime fencing for generated profile names. */
class DefaultPseudonymCacheTest {
    /** Only complete ASCII hexadecimal account IDs can seed a native pseudonym. */
    @Test
    fun canonicalAccountIdsTrimAndFoldAsciiHexOnly() {
        assertEquals(FIRST, canonicalAccountIdHexOrNull(" \t${FIRST.uppercase()}\n"))
        listOf("", " ", "a".repeat(63), "a".repeat(65), "g".repeat(64), "Ａ".repeat(64), "npub1abc")
            .forEach { assertNull(it, canonicalAccountIdHexOrNull(it)) }
    }

    /** Equivalent spellings share one entry, and repeating the same name does not publish a change. */
    @Test
    fun canonicalAliasesShareEntriesAndUnchangedWritesDoNotPublish() {
        val cache = DefaultPseudonymCache(ScopedCacheRegistry(), maxEntries = 2)
        assertTrue(cache.putIfCurrent(" ${FIRST.uppercase()} ", "Quiet Otter") { true })
        assertEquals("Quiet Otter", cache.get(FIRST))
        assertEquals("Quiet Otter", cache.get(" ${FIRST.uppercase()} "))
        assertFalse(cache.putIfCurrent(FIRST, "Quiet Otter") { true })
        assertTrue(cache.putIfCurrent(FIRST, "Calm Finch") { true })
        assertEquals("Calm Finch", cache.get(FIRST))
    }

    /** Reads protect the recently used entry when the bounded cache needs to evict a name. */
    @Test
    fun leastRecentlyUsedNamesAreEvicted() {
        val cache = DefaultPseudonymCache(ScopedCacheRegistry(), maxEntries = 2)
        cache.putIfCurrent(FIRST, "Quiet Otter") { true }
        cache.putIfCurrent(SECOND, "Calm Finch") { true }
        assertEquals("Quiet Otter", cache.get(FIRST))
        cache.putIfCurrent(THIRD, "Bright Fox") { true }
        assertEquals("Quiet Otter", cache.get(FIRST))
        assertNull(cache.get(SECOND))
        assertEquals("Bright Fox", cache.get(THIRD))
    }

    /** Invalid seeds and stale writes cannot replace a current account's cached name. */
    @Test
    fun staleAndInvalidWritesAreRejected() {
        val cache = DefaultPseudonymCache(ScopedCacheRegistry(), maxEntries = 2)
        cache.putIfCurrent(FIRST, "Quiet Otter") { true }
        assertFalse(cache.putIfCurrent(FIRST, "Stale Name") { false })
        assertFalse(cache.putIfCurrent(SECOND, "Stale Name") { false })
        assertFalse(cache.putIfCurrent("invalid", "Invalid Name") { true })
        assertEquals("Quiet Otter", cache.get(FIRST))
        assertNull(cache.get(SECOND))
        assertNull(cache.get("invalid"))
    }

    /** Both explicit clearing and the shared account registry remove generated profile names. */
    @Test
    fun explicitAndRegistryClearsDropNames() {
        val registry = ScopedCacheRegistry()
        val cache = DefaultPseudonymCache(registry, maxEntries = 2)
        cache.putIfCurrent(FIRST, "Quiet Otter") { true }
        cache.clear()
        assertNull(cache.get(FIRST))
        cache.putIfCurrent(SECOND, "Calm Finch") { true }
        registry.clearAll()
        assertNull(cache.get(SECOND))
    }

    /**
     * A name request that joins after the flight finished its reads keeps the flight open until it is consumed, and
     * cached or stale reservations never leave a request behind for a later flight.
     */
    @Test
    fun lateNameRequestsHoldTheFlightAndOnlyJoinersRecordThem() {
        val warms = AppProfileIdentityWarms(ScopedCacheRegistry())
        val owner = warms.reserveNpub(FIRST, { true }, { false }) as IdentityWarmReservation.Active
        assertTrue(owner.ownsRead)
        val joiner =
            warms.reserveNpub(FIRST, { true }, { false }, wantsDefaultPseudonym = true)
                as IdentityWarmReservation.Active
        assertFalse(joiner.ownsRead)
        assertTrue(warms.takeDefaultPseudonymRequestOrReleaseNpub(FIRST, owner.completion))
        assertFalse(warms.takeDefaultPseudonymRequestOrReleaseNpub(FIRST, owner.completion))
        val next = warms.reserveNpub(FIRST, { true }, { false }) as IdentityWarmReservation.Active
        assertTrue("a released flight admits a new owner", next.ownsRead)
        warms.releaseNpub(FIRST, next.completion)

        assertEquals(
            IdentityWarmReservation.Cached,
            warms.reserveNpub(SECOND, { true }, { true }, wantsDefaultPseudonym = true),
        )
        assertEquals(
            IdentityWarmReservation.Stale,
            warms.reserveNpub(SECOND, { false }, { false }, wantsDefaultPseudonym = true),
        )
        val keyOnly = warms.reserveNpub(SECOND, { true }, { false }) as IdentityWarmReservation.Active
        assertFalse(warms.takeDefaultPseudonymRequestOrReleaseNpub(SECOND, keyOnly.completion))
    }

    /** A superseded flight cannot consume or clear a replacement flight's pending pseudonym request. */
    @Test
    fun supersededFlightCannotConsumeSuccessorNameRequest() {
        val registry = ScopedCacheRegistry()
        val warms = AppProfileIdentityWarms(registry)
        val stale = warms.reserveNpub(FIRST, { true }, { false }) as IdentityWarmReservation.Active
        registry.clearAll()
        val replacement = warms.reserveNpub(FIRST, { true }, { false }) as IdentityWarmReservation.Active
        assertTrue(replacement.ownsRead)
        val joiner =
            warms.reserveNpub(FIRST, { true }, { false }, wantsDefaultPseudonym = true)
                as IdentityWarmReservation.Active
        assertFalse(joiner.ownsRead)
        assertFalse(warms.takeDefaultPseudonymRequestOrReleaseNpub(FIRST, stale.completion))
        assertTrue(warms.takeDefaultPseudonymRequestOrReleaseNpub(FIRST, replacement.completion))
        assertFalse(warms.takeDefaultPseudonymRequestOrReleaseNpub(FIRST, replacement.completion))
    }

    private companion object {
        val FIRST = "ab".repeat(32)
        val SECOND = "cd".repeat(32)
        val THIRD = "ef".repeat(32)
    }
}
