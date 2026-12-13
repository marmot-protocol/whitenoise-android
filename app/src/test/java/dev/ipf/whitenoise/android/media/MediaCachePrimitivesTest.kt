package dev.ipf.whitenoise.android.media

import android.util.AtomicFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.KeyGenerator

/** Pins the shared contracts of the media-cache primitives independently of their callers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MediaCachePrimitivesTest {
    @get:Rule val folder = TemporaryFolder()

    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val spec = VersionedEnvelopeSpec(magic = 0x574E5450, version = 1, aad = byteArrayOf(9), maxPayload = 64)

    /** A sealed envelope reopens to its payload under the same spec and key. */
    @Test
    fun versionedEnvelopeRoundTrips() {
        val file = AtomicFile(File(folder.root, "entry"))
        val payload = ByteArray(32) { it.toByte() }

        val written = sealVersionedAtomicEnvelope(file, spec, payload) { key }

        assertEquals(payload.size + VERSIONED_ENVELOPE_OVERHEAD, written)
        assertArrayEquals(payload, openVersionedAtomicEnvelope(file, spec) { key })
    }

    /** A wrong header is a miss that never resolves the key, so an unreadable key cannot trigger recovery. */
    @Test
    fun wrongEnvelopeMagicMissesWithoutResolvingKey() {
        val file = AtomicFile(File(folder.root, "entry"))
        sealVersionedAtomicEnvelope(file, spec, ByteArray(32) { 1 }) { key }

        val otherMagic = VersionedEnvelopeSpec(spec.magic + 1, spec.version, spec.aad, spec.maxPayload)
        val result =
            openVersionedAtomicEnvelope(file, otherMagic) {
                throw AssertionError("the key must not be resolved before the header is validated")
            }

        assertNull(result)
    }

    /** Entries expire after the TTL, the least recently used entry is evicted first, and clears fence stale puts. */
    @Test
    fun boundedTtlLruCacheHonorsTtlRecencyAndGeneration() {
        var now = 0L
        val cache = BoundedTtlLruCache<String, Int>(ttlMillis = 100, maxEntries = 2) { now }
        cache.put("a", 1)
        cache.put("b", 2)
        assertEquals(1, cache.get("a"))
        cache.put("c", 3)
        assertNull("the least recently used entry is evicted", cache.get("b"))
        assertEquals(1, cache.get("a"))

        now = 100
        assertNull("entries expire at their TTL", cache.get("a"))

        val generation = cache.currentGeneration()
        cache.clear()
        cache.put("late", 4, expectedGeneration = generation)
        assertNull("a put captured before clear() is dropped", cache.get("late"))
    }

    /** Retiring a scope, or every scope, invalidates tokens captured before it. */
    @Test
    fun generationTokenTrackerRetiresCapturedTokens() {
        val tracker = GenerationTokenTracker<String>()
        val (allA, scopedA) = tracker.capture("a")
        val (allB, scopedB) = tracker.capture("b")

        tracker.retireUnretained(setOf("b"))
        assertFalse(tracker.isCurrent("a", allA, scopedA))
        assertTrue(tracker.isCurrent("b", allB, scopedB))

        tracker.retireAll()
        var published = false
        tracker.publishIfCurrent("b", allB, scopedB) { published = true }
        assertFalse(published)
    }

    /** Matching sources get a new revision; others keep theirs, and global invalidation is reference counted. */
    @Test
    fun weakSourceRevisionFenceAdvancesOnlyMatchingSources() {
        val fence = WeakSourceRevisionFence<String>()
        val a = fence.revisionFor("a")
        val b = fence.revisionFor("b")

        fence.retireMatching { it == "a" }
        assertEquals(1L, a.get())
        assertEquals(0L, b.get())

        fence.beginGlobalInvalidation()
        fence.beginGlobalInvalidation()
        fence.endGlobalInvalidation()
        assertFalse(fence.isGlobalActive())
        fence.endGlobalInvalidation()
        assertTrue(fence.isGlobalActive())
    }
}
