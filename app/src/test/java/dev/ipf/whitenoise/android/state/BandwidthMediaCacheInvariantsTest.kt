package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.media.GiphySearchCache
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import dev.ipf.whitenoise.android.media.clearInactivePlaybackAndCheckRemaining
import dev.ipf.whitenoise.android.media.decodeGiphySearchResults
import dev.ipf.whitenoise.android.ui.conversation.media.GiphyPreviewLoader
import dev.ipf.whitenoise.android.ui.conversation.media.RemoteGiphyByteCache
import dev.ipf.whitenoise.android.ui.conversation.media.clearRemoteGiphyPickerCaches
import dev.ipf.whitenoise.android.ui.conversation.media.trimRemoteGiphyMemory
import dev.ipf.whitenoise.android.ui.conversation.nostr.downloadNostrVideo
import dev.ipf.whitenoise.android.ui.conversation.nostr.nostrVideoDirectory
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression invariants for media-cache bandwidth reductions: GIPHY compact preview renditions,
 * shared picker/search caches with sign-out and trim lifecycle hooks, and same-process Nostr
 * video replay caching with inactive-account wipe cleanup.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BandwidthMediaCacheInvariantsTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @After
    fun tearDown() {
        clearRemoteGiphyPickerCaches()
    }

    /** Verifies GIPHY search picks a compact stripped preview rendition while keeping full send media. */
    @Test
    fun giphySearchSelectsCompactStrippedPreviewWhileKeepingFullSendMedia() {
        val searchContext =
            Base64
                .getUrlEncoder()
                .withoutPadding()
                .encodeToString("cid=sender-id&rid=100w.webp".toByteArray())
        val images =
            JSONObject()
                .put(
                    "original",
                    JSONObject()
                        .put("url", "https://media.giphy.com/media/abc123/giphy.gif")
                        .put("width", "480")
                        .put("height", "360")
                        .put("frames", "30")
                        .put("size", "1600000"),
                ).put(
                    "fixed_width_small",
                    JSONObject()
                        .put("url", "https://media.giphy.com/media/abc123/100w.gif")
                        .put("webp", "https://media.giphy.com/media/v1.$searchContext/abc123/100w.webp?cid=sender-id")
                        .put("webp_size", "24000")
                        .put("width", "100")
                        .put("height", "75")
                        .put("frames", "20")
                        .put("size", "90000"),
                )
        val item = JSONObject().put("title", "Wave").put("username", "creator").put("images", images)
        val body = JSONObject().put("data", JSONArray().put(item)).toString()

        val result = requireNotNull(decodeGiphySearchResults(body)).single()
        assertEquals("https://media.giphy.com/media/abc123/giphy.gif", result.media.url)
        assertEquals("https://media.giphy.com/media/abc123/100w.webp", result.previewMedia.url)
        assertEquals("image/webp", requireNotNull(result.previewMedia.imageRequest()).mediaType)
    }

    /** Verifies GIPHY search and shared preview caches reuse responses across picker reopens until TTL expiry. */
    @Test
    fun giphySearchCacheAndSharedPreviewCacheEliminateReopenTraffic() =
        runBlocking {
            var now = 1_000L
            val searchCache = GiphySearchCache(ttlMillis = 60_000L, maxEntries = 2, nowMillis = { now })
            val sample =
                listOf(
                    dev.ipf.whitenoise.android.media.GiphySearchResult(
                        title = "Cat",
                        media = RemoteGiphyMedia("https://media.giphy.com/media/cat/giphy.gif", null),
                        previewMedia = RemoteGiphyMedia("https://media.giphy.com/media/cat/100w.webp", null),
                    ),
                )
            searchCache.put("  Cats ", "EN", sample)
            assertSame(sample, searchCache.get("cats", "en"))
            now += 60_000L
            assertNull(searchCache.get("cats", "en"))

            val sharedBytes = RemoteGiphyByteCache(maxBytes = 1024L * 1024L)
            val fetches = AtomicInteger()
            val payload = byteArrayOf(1, 2, 3, 4)
            val request = requireNotNull(sample.single().previewMedia.imageRequest())
            val firstLoader =
                GiphyPreviewLoader.withCache(sharedBytes) {
                    fetches.incrementAndGet()
                    payload
                }
            val secondLoader =
                GiphyPreviewLoader.withCache(sharedBytes) {
                    fetches.incrementAndGet()
                    payload
                }

            assertArrayEquals(payload, firstLoader.encodedBytes(request))
            assertArrayEquals(payload, secondLoader.encodedBytes(request))
            assertEquals(1, fetches.get())
        }

    /** Verifies sign-out clear and memory trim evict the process-wide GIPHY caches. */
    @Test
    fun remoteGiphyLifecycleHooksClearAndTrimSharedPickerCaches() {
        val url = "https://media.giphy.com/media/trim/100w.webp"
        GiphySearchCache.shared.put("cats", "en", emptyList())
        GiphyPreviewLoader.sharedCache.put(url, byteArrayOf(1, 2, 3, 4))

        trimRemoteGiphyMemory(PresentationMemoryTrim.EMPTY)
        assertNull(GiphyPreviewLoader.sharedCache.get(url))

        GiphyPreviewLoader.sharedCache.put(url, byteArrayOf(1, 2, 3, 4))
        clearRemoteGiphyPickerCaches()
        assertNull(GiphySearchCache.shared.get("cats", "en"))
        assertNull(GiphyPreviewLoader.sharedCache.get(url))
    }

    /** Verifies reopening the same Nostr video reuses the bounded replay cache with zero network refetches. */
    @Test
    fun nostrVideoReplayCacheServesSecondOpenAfterFirstPlayerDeletesDirectory() =
        runBlocking {
            val cacheRoot = temporary.newFolder("nostr-video-cache")
            val processDir = nostrVideoDirectory(cacheRoot).apply { mkdirs() }
            val networkRequests = AtomicInteger()
            val videoBytes = ByteArray(4096) { (it % 251).toByte() }
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        networkRequests.incrementAndGet()
                        Response
                            .Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(videoBytes.toResponseBody())
                            .build()
                    }.build()

            val videoUrl = "https://cdn.example/video-${UUID.randomUUID()}.mp4"
            val firstPlayerDir = File(processDir, UUID.randomUUID().toString()).apply { mkdirs() }
            val firstFile = requireNotNull(downloadNostrVideo(firstPlayerDir, videoUrl, client = client))
            assertArrayEquals(videoBytes, firstFile.readBytes())
            assertEquals(1, networkRequests.get())

            assertTrue(firstPlayerDir.deleteRecursively())

            val secondPlayerDir = File(processDir, UUID.randomUUID().toString()).apply { mkdirs() }
            val secondFile = requireNotNull(downloadNostrVideo(secondPlayerDir, videoUrl, client = client))
            assertArrayEquals(videoBytes, secondFile.readBytes())
            assertEquals(1, networkRequests.get())
        }

    /** Verifies inactive-account erase clears disposable replay copies while still reporting active players. */
    @Test
    fun inactiveAccountEraseClearsNostrVideoReplayCacheWithoutReportingResidue() =
        runBlocking {
            val cacheRoot = temporary.newFolder("nostr-video-inactive-wipe")
            val processDir = nostrVideoDirectory(cacheRoot).apply { mkdirs() }
            val videoBytes = ByteArray(1024) { 7 }
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        Response
                            .Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(videoBytes.toResponseBody())
                            .build()
                    }.build()

            val videoUrl = "https://cdn.example/wipe-${UUID.randomUUID()}.mp4"
            val playerDir = File(processDir, UUID.randomUUID().toString()).apply { mkdirs() }
            requireNotNull(downloadNostrVideo(playerDir, videoUrl, client = client))

            // While an active player still owns a file in its player directory, residue is still reported.
            assertTrue(clearInactivePlaybackAndCheckRemaining(cacheRoot))

            // Re-seed replay cache after closing the player; inactive erase must clear it with no residue.
            requireNotNull(downloadNostrVideo(playerDir, videoUrl, client = client))
            assertTrue(playerDir.deleteRecursively())
            assertFalse(clearInactivePlaybackAndCheckRemaining(cacheRoot))
        }
}
