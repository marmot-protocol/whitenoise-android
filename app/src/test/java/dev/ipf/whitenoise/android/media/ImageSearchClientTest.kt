package dev.ipf.whitenoise.android.media

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ImageSearchClientTest {
    @Test
    fun sanitizeAllowsOnlyPublicHttpsHosts() {
        assertNull(sanitizeHttpsAvatarUrl(null))
        assertNull(sanitizeHttpsAvatarUrl("  "))
        assertNull(sanitizeHttpsAvatarUrl("http://example.com/a.png"))
        assertNull(sanitizeHttpsAvatarUrl("https:///missing-host.png"))
        assertNull(sanitizeHttpsAvatarUrl("https://127.0.0.1/a.png"))
        assertNull(sanitizeHttpsAvatarUrl("https://192.168.1.1/a.png"))
        assertEquals("https://example.com/a.png", sanitizeHttpsAvatarUrl("https://example.com/a.png"))
        // Scheme-relative inputs are upgraded to https before validation.
        assertEquals("https://example.com/a.png", sanitizeHttpsAvatarUrl("//example.com/a.png"))
    }

    @Test
    fun sanitizeRejectsEmbeddedCredentials() {
        assertNull(sanitizeHttpsAvatarUrl("https://user:pass@example.com/a.png"))
        assertNull(sanitizeHttpsAvatarUrl("https://user@example.com/a.png"))
    }

    @Test
    fun decodedResultsAreCapped() {
        val results = JSONArray()
        repeat(MAX_IMAGE_SEARCH_RESULTS + 25) { index ->
            results.put(
                JSONObject()
                    .put("image", "https://example.com/$index.png")
                    .put("thumbnail", "https://example.com/thumb-$index.png")
                    .put("title", "Image $index"),
            )
        }

        val decoded = decodeImageSearchResults(JSONObject().put("results", results).toString())

        assertEquals(MAX_IMAGE_SEARCH_RESULTS, decoded.size)
        assertEquals("https://example.com/0.png", decoded.first().imageUrl)
        assertEquals("https://example.com/${MAX_IMAGE_SEARCH_RESULTS - 1}.png", decoded.last().imageUrl)
    }

    @Test
    fun decodedResultDisplayLabelsStripUnsafeUnicodeControls() {
        val results =
            JSONArray().put(
                JSONObject()
                    .put("image", "https://example.com/image.png")
                    .put("thumbnail", "https://example.com/thumb.png")
                    .put("url", "https://exa\u202Emple.com/page")
                    .put("title", "Safe\u202E Title\u200B"),
            )

        val decoded = decodeImageSearchResults(JSONObject().put("results", results).toString()).single()

        assertEquals("Safe Title", decoded.title)
        assertEquals("example.com", decoded.sourceHost)
    }

    @Test
    fun imageSearchCacheClearDropsEntriesAndBlocksStaleInFlightRepopulation() =
        runTest {
            val cache = ImageSearchCache(nowMillis = { 1_000L })
            val sample =
                listOf(
                    ImageSearchResult(
                        imageUrl = "https://example.com/a.png",
                        thumbnailUrl = "https://example.com/a-thumb.png",
                        sourceHost = "example.com",
                        dimensionsLabel = null,
                        title = "A",
                    ),
                )
            cache.put("cats", sample)
            assertEquals(sample, cache.get("cats"))

            cache.clear()
            assertNull(cache.get("cats"))

            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val inFlight =
                async {
                    cache.getOrLoad("secret query") {
                        started.complete(Unit)
                        release.await()
                        sample
                    }
                }
            started.await()
            // Simulate account switch/sign-out/wipe while a previous account's image search is still in flight.
            cache.clear()
            release.complete(Unit)
            assertEquals(sample, inFlight.await())
            assertNull(cache.get("secret query"))
        }
}
