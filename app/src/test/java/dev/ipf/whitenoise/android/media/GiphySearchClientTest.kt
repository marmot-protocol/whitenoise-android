package dev.ipf.whitenoise.android.media

import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.URLDecoder
import java.util.Base64

class GiphySearchClientTest {
    /** GIPHY API and media requests use a generic non-identifying User-Agent (#5398). */
    @Test
    fun giphyUserAgentIsGenericAndNonIdentifying() {
        assertEquals("Mozilla/5.0", GIPHY_USER_AGENT)
        assertFalse(GIPHY_USER_AGENT.contains("WhiteNoise", ignoreCase = true))
        assertFalse(GIPHY_USER_AGENT.contains("Android", ignoreCase = true))
    }

    /** Search inputs stay in their own encoded parameters, and blank or oversized inputs skip the request. */
    @Test
    fun buildsBoundedGiphySearchRequest() {
        val url = URI(requireNotNull(giphySearchUrl("  cat & 🐾  ", "test+key", "en")))
        assertEquals("api.giphy.com", url.host)
        assertEquals("/v1/gifs/search", url.path)
        val query =
            url.rawQuery.split('&').associate {
                it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
            }
        assertEquals(
            mapOf(
                "api_key" to "test+key",
                "q" to "cat & 🐾",
                "limit" to "24",
                "offset" to "0",
                "rating" to "pg-13",
                "lang" to "en",
                "bundle" to "messaging_non_clips",
            ),
            query,
        )
        assertNull(giphySearchUrl("   ", "test", "en"))
        assertNull(giphySearchUrl("x".repeat(51), "test", "en"))
        assertNull(giphySearchUrl("cats", "", "en"))
        assertNull(giphySearchUrl("cats", "test", "en", offset = -1))
        assertNull(giphySearchUrl("cats", "test", "en", offset = GIPHY_MAX_TOTAL_RESULTS))
    }

    /** Trending requests include messaging bundle filtering and enforce bounded offsets. */
    @Test
    fun buildsBoundedGiphyTrendingRequest() {
        val url = URI(requireNotNull(giphyTrendingUrl("test+key", offset = 24)))
        assertEquals("api.giphy.com", url.host)
        assertEquals("/v1/gifs/trending", url.path)
        val query =
            url.rawQuery.split('&').associate {
                it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
            }
        assertEquals(
            mapOf(
                "api_key" to "test+key",
                "limit" to "24",
                "offset" to "24",
                "rating" to "pg-13",
                "bundle" to "messaging_non_clips",
            ),
            query,
        )
        assertNull(giphyTrendingUrl(""))
        assertNull(giphyTrendingUrl("test", offset = -1))
        assertNull(giphyTrendingUrl("test", offset = GIPHY_MAX_TOTAL_RESULTS))
    }

    /** Pagination computes bounded next offsets and stops once the page ceiling or total count is reached. */
    @Test
    fun decodesBoundedPaginationMetadata() {
        val item =
            JSONObject().put(
                "images",
                JSONObject().put("original", rendition("https://media.giphy.com/media/cat/giphy.gif")),
            )
        val firstPage =
            JSONObject()
                .put("data", JSONArray().put(item))
                .put("pagination", JSONObject().put("total_count", 100).put("count", 24).put("offset", 0))
                .toString()
        val decodedFirst = requireNotNull(decodeGiphySearchPage(firstPage, requestedOffset = 0))
        assertTrue(decodedFirst.hasMore)
        assertEquals(24, decodedFirst.nextOffset)

        val finalPage =
            JSONObject()
                .put("data", JSONArray().put(item))
                .put("pagination", JSONObject().put("total_count", 100).put("count", 24).put("offset", 48))
                .toString()
        val decodedFinal = requireNotNull(decodeGiphySearchPage(finalPage, requestedOffset = 48))
        assertFalse(decodedFinal.hasMore)
        assertNull(decodedFinal.nextOffset)
    }

    /** Prefers an equally sized full rendition over a downsampled one, falling back when full ones are unusable. */
    @Test
    fun fallsBackToDownsampledSendRendition() {
        val fullUrl = "https://media.giphy.com/media/paws/200.gif"
        val downsampledUrl = "https://media.giphy.com/media/paws/200_d.gif"
        val bothImages =
            JSONObject()
                .put("fixed_height_downsampled", rendition(downsampledUrl, size = "180000"))
                .put("fixed_height", rendition(fullUrl, size = "350000"))
        val preferred =
            requireNotNull(decodeGiphySearchPage(response(JSONObject().put("images", bothImages)))).results.single()
        assertEquals(fullUrl, preferred.media.url)

        val fallbackImages =
            JSONObject()
                .put("original", rendition("https://media.giphy.com/media/paws/giphy.gif", size = "6000000"))
                .put("fixed_height_downsampled", rendition(downsampledUrl, size = "350000"))
        val fallback =
            requireNotNull(decodeGiphySearchPage(response(JSONObject().put("images", fallbackImages)))).results.single()
        assertEquals(downsampledUrl, fallback.media.url)
    }

    /** Trending and paginated search entries stay isolated in the cache and honor generation-fenced clears. */
    @Test
    fun cachesTrendingAndPaginatedSearchPagesIndependently() {
        var now = 1_000L
        val cache = GiphySearchCache(ttlMillis = 60_000L, maxEntries = 8, nowMillis = { now })
        val page0 = GiphySearchPage(emptyList(), nextOffset = 24, hasMore = true)
        val page1 = GiphySearchPage(emptyList(), nextOffset = 48, hasMore = true)
        val trending0 = GiphySearchPage(emptyList(), nextOffset = 24, hasMore = true)
        val generation = cache.currentGeneration()

        cache.putSearchPage("cats", "en", offset = 0, page = page0, expectedGeneration = generation)
        cache.putSearchPage("cats", "en", offset = 24, page = page1, expectedGeneration = generation)
        cache.putTrendingPage(offset = 0, page = trending0, expectedGeneration = generation)

        assertEquals(page0, cache.getSearchPage("CATS", "EN", offset = 0))
        assertEquals(page1, cache.getSearchPage("cats", "en", offset = 24))
        assertEquals(trending0, cache.getTrendingPage(offset = 0))

        cache.clear()
        assertNull(cache.getTrendingPage(offset = 0))
        assertNull(cache.getSearchPage("cats", "en", offset = 24))
        cache.putTrendingPage(offset = 0, page = trending0, expectedGeneration = generation)
        assertNull(cache.getTrendingPage(offset = 0))
    }

    /** Oversize and wrong-host renditions are skipped, while the selected result round-trips through chat parsing. */
    @Test
    fun selectsBoundedMediaAndKeepsAttribution() {
        val images =
            JSONObject()
                .put("original", rendition("https://media.giphy.com/media/paws/giphy.gif", size = "6000000"))
                .put("downsized_medium", rendition("https://media.giphy.com.evil.test/media/paws/200.gif"))
                .put("downsized", rendition("https://media.giphy.com/media/paws/200.gif"))

        val item = JSONObject().put("title", "  Happy paws ").put("username", " Test\nCreator ").put("images", images)
        val results = requireNotNull(decodeGiphySearchPage(response(item, item))).results
        val result = results.single()

        assertEquals("Happy paws", result.title)
        assertEquals("https://media.giphy.com/media/paws/200.gif\nvia GIPHY · Test Creator", result.media.wireText())
        assertEquals(result.media, RemoteGiphyMedia.parse(result.media.wireText()))
    }

    /** Provider tracking queries and fragments never enter preview requests or the sent message. */
    @Test
    fun stripsProviderTrackingFromSelectedMedia() {
        val url = "https://media.giphy.com/media/cat/giphy.gif"
        val tracked = "$url?cid=sender-id&rid=giphy.gif&ct=g#provider-fragment"
        val item = JSONObject().put("images", JSONObject().put("original", rendition(tracked)))
        val result = requireNotNull(decodeGiphySearchPage(response(item))).results.single()
        assertEquals(url, result.media.url)
        assertEquals(url, requireNotNull(result.media.imageRequest()).url)
        assertEquals("$url\nvia GIPHY", result.media.wireText())
    }

    /** The current search-context path must never link a recipient's download to the sender's search. */
    @Test
    fun stripsEncodedSearchContextFromProviderPath() {
        val context =
            Base64
                .getUrlEncoder()
                .withoutPadding()
                .encodeToString("cid=sender-id&ep=v1_gifs_search&rid=giphy.gif&ct=g".toByteArray())
        for (host in listOf("media.giphy.com", "media2.giphy.com", "i.giphy.com")) {
            val url = "https://$host/media/Cat123/200.gif"
            val tracked = "https://$host/media/v1.$context/Cat123/200.gif?cid=sender-id#provider-fragment"
            val item = JSONObject().put("images", JSONObject().put("original", rendition(tracked)))
            val result = requireNotNull(decodeGiphySearchPage(response(item))).results.single()
            assertEquals(url, result.media.url)
            assertEquals(url, requireNotNull(result.media.imageRequest()).url)
            assertEquals("$url\nvia GIPHY", result.media.wireText())
            assertEquals(result.media, RemoteGiphyMedia.parse(result.media.wireText()))
        }
    }

    /** Unknown or encoded path layouts are rejected instead of accidentally retaining tracking segments. */
    @Test
    fun rejectsAmbiguousProviderPaths() {
        for (path in listOf(
            "v1.sender-token/giphy.gif",
            "v2.sender-token/cat/giphy.gif",
            "v1.sender-token/cat/extra/giphy.gif",
            "cat%2Fsender-token/giphy.gif",
            "cat/giphy%2Egif",
        )) {
            val images = JSONObject().put("original", rendition("https://media.giphy.com/media/$path"))
            val item = JSONObject().put("images", images)
            assertEquals(emptyList<GiphySearchResult>(), decodeGiphySearchPage(response(item))?.results)
        }
    }

    /** A smaller GIF is both previewed and sent when the original exceeds the preferred download budget. */
    @Test
    fun prefersTheLargestRenditionUnderTwoMebibytes() {
        val bestUrl = "https://media.giphy.com/media/paws/200.gif"
        val smaller = rendition("https://media.giphy.com/media/paws/100.gif", size = "200000").put("width", "100")
        val original = rendition("https://media.giphy.com/media/paws/giphy.gif", size = "3000000").put("width", "480")
        val images =
            JSONObject()
                .put("original", original)
                .put("downsized", rendition(bestUrl, size = "1000000"))
                .put("fixed_width_small", smaller)
        val body = response(JSONObject().put("images", images))
        val page = requireNotNull(decodeGiphySearchPage(body))
        val result = page.results.single()
        assertEquals(bestUrl, result.media.url)
    }

    /** Downsampled renditions use GIPHY's six-frame budget instead of an over-budget original frame count. */
    @Test
    fun downsampledRenditionUsesSixFrameBudgetWhenOriginalExceedsFrameCap() {
        val downsampledUrl = "https://media.giphy.com/media/longclip/200_d.gif"
        val original =
            rendition("https://media.giphy.com/media/longclip/giphy.gif", size = "3000000")
                .put("frames", "999")
        val downsampled =
            JSONObject()
                .put("url", downsampledUrl)
                .put("width", "200")
                .put("height", "200")
                .put("size", "180000")
        val images = JSONObject().put("original", original).put("fixed_height_downsampled", downsampled)
        val page = requireNotNull(decodeGiphySearchPage(response(JSONObject().put("images", images))))
        val result = page.results.single()
        assertEquals(downsampledUrl, result.media.url)
        assertEquals(downsampledUrl, result.previewMedia.url)
    }

    /** Distinguishes a failed response from a valid response with no admissible GIF. */
    @Test
    fun rejectsMalformedResponsesAndOverBudgetAnimations() {
        assertNull(decodeGiphySearchPage("{\"wrong\":[]}"))
        val expensive =
            rendition("https://media.giphy.com/media/paws/giphy.gif")
                .put("width", "1000")
                .put("height", "1000")
                .put("frames", "100")
        val item = JSONObject().put("images", JSONObject().put("original", expensive))
        assertEquals(emptyList<GiphySearchResult>(), decodeGiphySearchPage(response(item))?.results)
    }

    /** Truncating a creator at a word boundary must not make its own envelope unparseable. */
    @Test
    fun trimmedAttributionAlwaysRoundTrips() {
        val url = "https://media.giphy.com/media/cat/giphy.gif"
        val creator = "a".repeat(79)
        val item =
            JSONObject()
                .put("username", "$creator Studio")
                .put("images", JSONObject().put("original", rendition(url)))
        val result = requireNotNull(decodeGiphySearchPage(response(item))).results.single()
        assertEquals(RemoteGiphyMedia(url, creator), RemoteGiphyMedia.parse(result.media.wireText()))
    }

    /** An unstable display name or username must not hide a later creator that the message parser accepts. */
    @Test
    fun skipsUnstableCreatorsBeforeSelectingFallbackAttribution() {
        val url = "https://media.giphy.com/media/cat/giphy.gif"
        val unstable = "e\u200B\u0301"
        val users =
            listOf(
                JSONObject().put("display_name", "Display name").put("username", "Creator") to "Display name",
                JSONObject().put("display_name", unstable).put("username", "Creator") to "Creator",
                JSONObject().put("display_name", unstable).put("username", unstable) to "Fallback",
            )
        for ((user, expected) in users) {
            val item =
                JSONObject()
                    .put("user", user)
                    .put("username", "Fallback")
                    .put("images", JSONObject().put("original", rendition(url)))
            val result = requireNotNull(decodeGiphySearchPage(response(item))).results.single()
            assertEquals(RemoteGiphyMedia(url, expected), result.media)
            assertEquals(result.media, RemoteGiphyMedia.parse(result.media.wireText()))
        }
    }

    /** The GIF remains sendable without a creator when sanitizing again would change every candidate. */
    @Test
    fun omitsUnstableCreatorsAndKeepsTheGif() {
        val url = "https://media.giphy.com/media/cat/giphy.gif"
        for (creator in listOf("e\u200B\u0301", "e\u034F\u0301", "\u1100\u200B\u1161")) {
            val item =
                JSONObject()
                    .put("user", JSONObject().put("display_name", creator).put("username", creator))
                    .put("username", creator)
                    .put("images", JSONObject().put("original", rendition(url)))
            val result = requireNotNull(decodeGiphySearchPage(response(item))).results.single()
            assertEquals(RemoteGiphyMedia(url, null), result.media)
            assertEquals("$url\nvia GIPHY", result.media.wireText())
            assertEquals(result.media, RemoteGiphyMedia.parse(result.media.wireText()))
        }
    }

    /** Supplies an admissible provider rendition without depending on the network. */
    private fun rendition(
        url: String,
        size: String = "1500",
    ): JSONObject =
        JSONObject()
            .put("url", url)
            .put("width", "240")
            .put("height", "120")
            .put("size", size)

    /** Wraps provider results in the same response shape consumed by search. */
    private fun response(vararg items: JSONObject): String {
        val data = JSONArray(items.toList())
        return JSONObject().put("data", data).toString()
    }
}
