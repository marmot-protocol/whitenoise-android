package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class MentionProfileResolutionTest {
    @Test
    fun conversionRunsOncePerStringAcrossRepeatedReads() {
        val cache = NostrEntityAccountIdCache()
        val calls = AtomicInteger(0)
        repeat(50) {
            assertEquals("aa", cache.resolve("npub1a", rememberMisses = true) { calls.incrementAndGet().let { "aa" } })
            assertEquals("bb", cache.resolve("npub1b", rememberMisses = true) { "bb" })
        }
        assertEquals(1, calls.get())
    }

    @Test
    fun missesAreRememberedOnlyWhenAllowed() {
        val cache = NostrEntityAccountIdCache()
        val calls = AtomicInteger(0)
        repeat(3) { assertNull(cache.resolve("bad", rememberMisses = true) { calls.incrementAndGet().let { null } }) }
        assertEquals(1, calls.get())
        repeat(3) { assertNull(cache.resolve("late", rememberMisses = false) { calls.incrementAndGet().let { null } }) }
        assertEquals(4, calls.get())
        assertEquals("cc", cache.resolve("late", rememberMisses = false) { "cc" })
    }

    @Test
    fun cacheIsBoundedAndEvictsLeastRecentlyUsed() {
        val cache = NostrEntityAccountIdCache(maxEntries = 2)
        val calls = AtomicInteger(0)
        val upper: (String) -> String? = { key -> key.uppercase().also { calls.incrementAndGet() } }

        fun read(key: String) = cache.resolve(key, rememberMisses = true, convert = upper)
        read("a")
        read("b")
        read("a")
        read("c")
        assertEquals(2, cache.size)
        assertEquals(3, calls.get())
        read("a")
        assertEquals(3, calls.get())
        read("b")
        assertEquals(4, calls.get())
    }

    @Test
    fun profileRequestsDeferUntilAfterCompositionAndCoalesce() {
        val deferred = ArrayDeque<() -> Unit>()
        val fetched = mutableListOf<String>()
        val requests = MentionProfileRequests(defer = { deferred.addLast(it) }, fetch = { fetched += it })
        repeat(5) { requests.request("peer") }
        requests.request("other")
        assertEquals("nothing may fetch inline", emptyList<String>(), fetched)
        assertEquals(2, deferred.size)
        while (deferred.isNotEmpty()) deferred.removeFirst()()
        assertEquals(listOf("peer", "other"), fetched)
        requests.request("peer")
        deferred.removeFirst()()
        assertEquals(listOf("peer", "other", "peer"), fetched)
    }
}
