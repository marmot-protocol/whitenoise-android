package dev.ipf.whitenoise.android.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ByteSizeLruCacheTest {
    /** The device budget admits larger entries without dropping thumbnails loaded before the probe. */
    @Test
    fun largerDeviceBudgetKeepsStartupEntries() {
        val cache = ByteSizeLruCache<String, ByteArray>(100, { it.size }, maxEntryBytes = 100)
        cache.put("startup", ByteArray(40))
        assertNull(cache.put("large", ByteArray(120)))
        assertNull(cache.get("large"))

        cache.increaseCapacity(totalBytes = 200, entryBytes = 200)
        cache.put("large", ByteArray(120))

        assertEquals(listOf("startup", "large"), cache.keysSnapshot())
        assertEquals(160L, cache.residentBytes())
    }

    /** Active holds can exceed a trim target while unheld LRU entries are still released. */
    @Test
    fun trimKeepsHeldKeysAndReleasesThemOnTheNextUnheldTrim() {
        val cache = ByteSizeLruCache<String, ByteArray>(100, { it.size })
        cache.put("held", ByteArray(30))
        cache.put("expendable", ByteArray(40))
        assertEquals(40L, cache.trimToSize(0) { it == "held" })
        assertEquals(30L, cache.residentBytes())
        assertEquals(30L, cache.trimToSize(0))
        assertEquals(0L, cache.residentBytes())
    }

    /** A trim is LRU, accounts exact bytes, and does not permanently lower the insertion capacity. */
    @Test
    fun trimReleasesOldestReferencesAndKeepsTheNormalCapacity() {
        val evicted = mutableListOf<ByteArray>()
        val cache = ByteSizeLruCache<String, ByteArray>(100, { it.size }, onEvicted = evicted::add)
        val first = ByteArray(30)
        val second = ByteArray(30)
        val third = ByteArray(30)
        cache.put("first", first)
        cache.put("second", second)
        cache.put("third", third)
        cache.get("first")
        assertEquals(60L, cache.trimToSize(50))
        assertEquals(listOf(second, third), evicted)
        assertEquals(listOf("first"), cache.keysSnapshot())
        assertEquals(0L, cache.trimToSize(50))
        cache.put("return", ByteArray(60))
        assertEquals(90L, cache.residentBytes())
        assertEquals(2, cache.size())
    }

    /** Non-heap owners survive even a zero-byte trim, and callbacks see each evicted value once. */
    @Test
    fun trimPreservesNonEvictableOwnersAndRejectsNegativeTargets() {
        val removed = mutableListOf<String>()
        val cache =
            ByteSizeLruCache<String, String>(
                maxBytes = 100,
                sizeOf = { 10 },
                onEntryRemoved = removed::add,
                isEvictable = { it != "owner" },
            )
        cache.put("owner", "owner")
        cache.put("pixels", "pixels")
        assertEquals(10L, cache.trimToSize(0))
        assertEquals(listOf("pixels"), removed)
        assertEquals("owner", cache.get("owner"))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { cache.trimToSize(-1) }
    }

    @Test
    fun emptyCache_getReturnsNull() {
        val cache = ByteSizeLruCache<String, ByteArray>(maxBytes = 100, sizeOf = { it.size })
        assertNull(cache.get("absent"))
        assertEquals(0, cache.size())
        assertEquals(0L, cache.residentBytes())
    }

    @Test
    fun putThenGet_roundTrips() {
        val cache = ByteSizeLruCache<String, ByteArray>(maxBytes = 100, sizeOf = { it.size })
        val payload = ByteArray(40)
        cache.put("k", payload)
        assertNotNull(cache.get("k"))
        assertEquals(40L, cache.residentBytes())
    }

    @Test
    fun underCap_noEviction() {
        val cache = ByteSizeLruCache<String, ByteArray>(maxBytes = 100, sizeOf = { it.size })
        cache.put("a", ByteArray(30))
        cache.put("b", ByteArray(30))
        cache.put("c", ByteArray(30))
        assertEquals(3, cache.size())
        assertEquals(90L, cache.residentBytes())
    }

    @Test
    fun evictsPastCap_withoutThrowing() {
        // The exact regression the agent flagged — the previous inline impl
        // threw IllegalStateException at the third put because it called
        // `iterator()` multiple times per eviction step.
        val cache = ByteSizeLruCache<String, ByteArray>(maxBytes = 100, sizeOf = { it.size })
        cache.put("a", ByteArray(60))
        cache.put("b", ByteArray(60)) // forces eviction of "a"
        assertNull(cache.get("a"))
        assertNotNull(cache.get("b"))
        assertEquals(1, cache.size())
        assertEquals(60L, cache.residentBytes())
    }

    @Test
    fun evictsMultipleEntries_inInsertionOrder() {
        // Cap small; insert several big entries; oldest must go first.
        val cache = ByteSizeLruCache<String, ByteArray>(maxBytes = 100, sizeOf = { it.size })
        cache.put("a", ByteArray(40))
        cache.put("b", ByteArray(40))
        cache.put("c", ByteArray(40))
        cache.put("d", ByteArray(40)) // pushes resident to 160 → evict a, b
        assertNull(cache.get("a"))
        assertNull(cache.get("b"))
        assertNotNull(cache.get("c"))
        assertNotNull(cache.get("d"))
        assertTrue(cache.residentBytes() <= 100)
    }

    @Test
    fun get_promotesEntryToMru_andProtectsItFromEviction() {
        // LRU semantics: accessing "a" makes it the most-recently-used, so
        // a subsequent eviction must remove "b" (now the LRU) instead.
        val cache = ByteSizeLruCache<String, ByteArray>(maxBytes = 100, sizeOf = { it.size })
        cache.put("a", ByteArray(40))
        cache.put("b", ByteArray(40))
        cache.get("a") // promote
        cache.put("c", ByteArray(40)) // resident 120, evict LRU which is now "b"
        assertNotNull(cache.get("a"))
        assertNull(cache.get("b"))
        assertNotNull(cache.get("c"))
    }

    @Test
    fun replacingKey_updatesResidentBytesNotAdds() {
        val cache = ByteSizeLruCache<String, ByteArray>(maxBytes = 100, sizeOf = { it.size })
        cache.put("k", ByteArray(40))
        cache.put("k", ByteArray(70)) // replace, not duplicate
        assertEquals(1, cache.size())
        assertEquals(70L, cache.residentBytes())
    }

    @Test
    fun clear_resetsStateAndResidentBytes() {
        val cache = ByteSizeLruCache<String, ByteArray>(maxBytes = 100, sizeOf = { it.size })
        cache.put("a", ByteArray(30))
        cache.put("b", ByteArray(30))
        cache.clear()
        assertEquals(0, cache.size())
        assertEquals(0L, cache.residentBytes())
        assertNull(cache.get("a"))
    }

    @Test
    fun singleValueLargerThanCap_evictsItselfThenIsAbsent() {
        // Edge case: a value bigger than the cap. The loop should evict
        // until resident <= maxBytes, which means evicting the just-inserted
        // entry. Cache ends empty, no exception.
        val cache = ByteSizeLruCache<String, ByteArray>(maxBytes = 50, sizeOf = { it.size })
        cache.put("big", ByteArray(80))
        assertEquals(0, cache.size())
        assertEquals(0L, cache.residentBytes())
    }

    @Test
    fun nonPositiveSizeOf_isClampedSoCapStillBounds() {
        // A sizeOf returning 0/negative would otherwise never count toward the
        // cap; each entry is charged >= 1 byte so eviction still bounds size.
        val cache = ByteSizeLruCache<String, String>(maxBytes = 3, sizeOf = { 0 })
        repeat(10) { cache.put("k$it", "v$it") }
        assertTrue("resident should be bounded by cap", cache.residentBytes() <= 3L)
        assertTrue("size should be bounded by cap", cache.size() <= 3)
    }

    @Test
    fun evictedRemovedAndClearedEntriesInvokeRemovalCallback() {
        val removed = mutableListOf<String>()
        val cache =
            ByteSizeLruCache<String, String>(
                maxBytes = 6,
                sizeOf = { it.length },
                onEntryRemoved = { removed += it },
            )

        cache.put("a", "aaa")
        cache.put("b", "bbb")
        cache.put("c", "ccc")
        cache.remove("b")
        cache.put("d", "ddd")
        cache.clear()

        assertEquals(listOf("aaa", "bbb", "ccc", "ddd"), removed)
    }

    /** Replacement, explicit removal, and clear do not inflate the capacity-eviction metric. */
    @Test
    fun evictionCallbackExcludesReplacementRemovalAndClear() {
        val evicted = mutableListOf<String>()
        val cache =
            ByteSizeLruCache<String, String>(
                maxBytes = 6,
                sizeOf = { it.length },
                onEvicted = { evicted += it },
            )

        cache.put("a", "aaa")
        cache.put("a", "bbb")
        cache.put("c", "ccc")
        cache.remove("a")
        cache.put("d", "ddd")
        cache.clear()
        assertEquals(emptyList<String>(), evicted)

        cache.put("e", "eee")
        cache.put("f", "fff")
        cache.put("g", "ggg")
        assertEquals(listOf("eee"), evicted)
    }

    @Test
    fun sameInstanceReplaceDoesNotInvokeRemovalCallback() {
        val removed = mutableListOf<String>()
        val value = "same"
        val cache =
            ByteSizeLruCache<String, String>(
                maxBytes = 100,
                sizeOf = { it.length },
                onEntryRemoved = { removed += it },
            )

        cache.put("k", value)
        cache.put("k", value)

        assertEquals(value, cache.get("k"))
        assertEquals(4L, cache.residentBytes())
        assertEquals(emptyList<String>(), removed)
    }

    /** An entry larger than the per-entry cap is refused and still replaces the key's previous value. */
    @Test
    fun oversizedEntryIsNotCachedAndRemovesPreviousValue() {
        val removed = mutableListOf<String>()
        val cache =
            ByteSizeLruCache<String, String>(
                maxBytes = 100,
                maxEntryBytes = 10,
                sizeOf = { it.length },
                onEntryRemoved = { removed += it },
            )

        cache.put("k", "small")
        cache.put("k", "this value is too large")

        assertNull(cache.get("k"))
        assertEquals(0L, cache.residentBytes())
        assertEquals(listOf("small"), removed)
    }

    /**
     * An entry that opted out of eviction is skipped and charged nothing, so an evictable entry filling
     * the cap exactly keeps itself, and only older evictable entries make room.
     */
    @Test
    fun nonEvictableEntriesAreSkippedAndChargedNothing() {
        val cache =
            ByteSizeLruCache<String, ByteArray>(
                maxBytes = 100,
                sizeOf = { it.size },
                isEvictable = { it.isNotEmpty() },
            )
        cache.put("file-backed", ByteArray(0))
        cache.put("full", ByteArray(100))
        assertNotNull("an exact fit is not evicted on its own insert", cache.get("full"))
        assertEquals(100L, cache.residentBytes())

        cache.put("newer", ByteArray(60))

        assertNotNull(cache.get("file-backed"))
        assertNull(cache.get("full"))
        assertNotNull(cache.get("newer"))
        assertEquals(60L, cache.residentBytes())
        cache.remove("file-backed")
        assertEquals(60L, cache.residentBytes())
    }

    /** An owner hears each stored key after capacity eviction ran, and a refused oversized entry is not reported. */
    @Test
    fun onPutHearsStoredKeysAfterCapacityEviction() {
        val heard = mutableListOf<Pair<String, List<String>>>()
        lateinit var cache: ByteSizeLruCache<String, ByteArray>
        cache =
            ByteSizeLruCache(
                maxBytes = 50,
                sizeOf = { it.size },
                maxEntryBytes = 50,
                onPut = { key -> heard += key to cache.keysSnapshot() },
            )
        cache.put("first", ByteArray(30))
        cache.put("second", ByteArray(30))
        cache.put("oversized", ByteArray(60))

        assertEquals(listOf("first" to listOf("first"), "second" to listOf("second")), heard)
    }

    /** Reading the entries for a budget pass neither promotes nor copies values. */
    @Test
    fun entriesSnapshotReadsLeastRecentlyUsedFirstWithoutPromoting() {
        val cache = ByteSizeLruCache<String, ByteArray>(100, { it.size })
        val first = ByteArray(10)
        cache.put("first", first)
        cache.put("second", ByteArray(10))
        cache.get("first")

        val snapshot = cache.entriesSnapshot()

        assertEquals(listOf("second", "first"), snapshot.map { it.first })
        assertSame(first, snapshot.last().second)
        assertEquals(listOf("second", "first"), cache.keysSnapshot())
    }

    /**
     * A value whose content moves out of the heap is re-counted in place: its charge drops to nothing once it opts
     * out of eviction, without promoting or evicting anything. An absent key runs nothing.
     */
    @Test
    fun recountRechargesAValueChangedInPlaceWithoutPromoting() {
        val cache =
            ByteSizeLruCache<String, MutableList<Int>>(
                maxBytes = 100,
                sizeOf = { it.sum() },
                isEvictable = { it.isNotEmpty() },
            )
        cache.put("moved", mutableListOf(40))
        cache.put("kept", mutableListOf(30))

        val moved =
            cache.recount("moved") { value ->
                value.clear()
                true
            }
        assertTrue(moved)
        assertEquals(30L, cache.residentBytes())
        assertEquals(listOf("moved", "kept"), cache.keysSnapshot())

        val refused =
            cache.recount("kept") { value ->
                value.add(5)
                false
            }
        assertFalse(refused)
        assertEquals("a refused change is still re-counted as it stands", 35L, cache.residentBytes())

        var ran = false
        val absent =
            cache.recount("absent") {
                ran = true
                true
            }
        assertFalse(absent)
        assertFalse(ran)

        cache.put("large", mutableListOf(70))
        assertEquals("the moved value is no longer evictable", listOf("moved", "large"), cache.keysSnapshot())
    }
}
