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

    private companion object {
        val FIRST = "ab".repeat(32)
        val SECOND = "cd".repeat(32)
        val THIRD = "ef".repeat(32)
    }
}
