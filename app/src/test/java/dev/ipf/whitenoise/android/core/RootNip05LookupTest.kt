package dev.ipf.whitenoise.android.core

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercises the production cache and JSON parser with a local response in place of HTTPS. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RootNip05LookupTest {
    /** Both spellings share a lookup. An unrelated name published at a different host cannot stand in for the root. */
    @Test
    fun rootQueriesUseOneCacheKeyAndRequireTheUnderscoreRecord() =
        runTest {
            val cache = DirectoryLookupCache<String>(positiveTtlMillis = 60_000L, negativeTtlMillis = 10_000L) { 0L }
            val key = "e".repeat(64)
            val id = ChatListIdentifierSearch.classify("Example.COM.") as ChatListIdentifierSearch.Identifier.Nip05
            val result =
                Nip05Resolver.resolveWithCache(id.identifier, cache) { url ->
                    assertEquals("https://example.com/.well-known/nostr.json?name=_", url.toString())
                    """{"names":{"_":"$key"}}"""
                }
            assertEquals(key, result)
            assertEquals(key, Nip05Resolver.resolveWithCache("_@example.com", cache) { error("second fetch") })
            assertNull(
                Nip05Resolver.resolveWithCache("_@other.example", cache) { """{"names":{"bob":"$key"}}""" },
            )
        }
}
