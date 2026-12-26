package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.media.GiphySearchCache
import dev.ipf.whitenoise.android.media.GiphySearchPage
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import dev.ipf.whitenoise.android.media.clearInactivePlaybackAndCheckRemaining
import dev.ipf.whitenoise.android.media.decodeGiphySearchPage
import dev.ipf.whitenoise.android.media.wipeSessionAttachmentPlaintext
import dev.ipf.whitenoise.android.ui.conversation.media.GiphyPreview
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
 * shared picker/search caches with sign-out and trim lifecycle hooks, and zero plaintext video
 * retention after a Nostr video player closes.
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

        val result = requireNotNull(decodeGiphySearchPage(body)).results.single()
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
            searchCache.putSearchPage(
                "  Cats ",
                "EN",
                page = GiphySearchPage(sample, nextOffset = null, hasMore = false),
            )
            assertSame(sample, searchCache.getSearchPage("cats", "en")?.results)
            now += 60_000L
            assertNull(searchCache.getSearchPage("cats", "en"))

            val sharedBytes = RemoteGiphyByteCache(maxBytes = 1024L * 1024L)
            val fetches = AtomicInteger()
            val payload = byteArrayOf(1, 2, 3, 4)
            val request = requireNotNull(sample.single().previewMedia.imageRequest())
            val firstLoader =
                GiphyPreviewLoader(sharedBytes) {
                    fetches.incrementAndGet()
                    payload
                }
            val secondLoader =
                GiphyPreviewLoader(sharedBytes) {
                    fetches.incrementAndGet()
                    payload
                }

            assertArrayEquals(payload, firstLoader.encodedBytes(request))
            assertArrayEquals(payload, secondLoader.encodedBytes(request))
            assertEquals(1, fetches.get())
        }

    /** Verifies sign-out clear and memory trim evict the process-wide GIPHY caches and fence stale writes. */
    @Test
    fun remoteGiphyLifecycleHooksClearAndTrimSharedPickerCaches() {
        val url = "https://media.giphy.com/media/trim/100w.webp"
        val generationBeforeClear = GiphySearchCache.shared.currentGeneration()
        GiphySearchCache.shared.putSearchPage(
            "cats",
            "en",
            page = GiphySearchPage(emptyList(), nextOffset = null, hasMore = false),
        )
        val previews = GiphyPreviewLoader.sharedPreviews
        val preview = GiphyPreview(emptyList())
        GiphyPreviewLoader.sharedCache.put(url, byteArrayOf(1, 2, 3, 4))
        previews.put(url, preview, previews.generation)

        trimRemoteGiphyMemory(PresentationMemoryTrim.EMPTY)
        assertNull(GiphyPreviewLoader.sharedCache.get(url))
        assertNull(previews.get(url))

        val recordingStartedIn = previews.generation
        GiphyPreviewLoader.sharedCache.put(url, byteArrayOf(1, 2, 3, 4))
        previews.put(url, preview, recordingStartedIn)
        assertSame(preview, previews.get(url))
        clearRemoteGiphyPickerCaches()
        assertNull(GiphySearchCache.shared.getSearchPage("cats", "en"))
        assertNull(GiphyPreviewLoader.sharedCache.get(url))
        assertNull(previews.get(url))
        previews.put(url, preview, recordingStartedIn)
        assertNull("A recording that began before sign-out is not kept", previews.get(url))

        // An in-flight search captured before sign-out clear must not refill the cache.
        GiphySearchCache.shared.putSearchPage(
            "cats",
            "en",
            page = GiphySearchPage(emptyList(), nextOffset = null, hasMore = false),
            expectedGeneration = generationBeforeClear,
        )
        assertNull(GiphySearchCache.shared.getSearchPage("cats", "en"))
    }

    /** Verifies closing a Nostr video player leaves zero plaintext video copies anywhere on disk. */
    @Test
    fun closingNostrVideoPlayerLeavesNoPlaintextReplayFilesOnDisk() =
        runBlocking {
            val cacheRoot = temporary.newFolder("nostr-video-no-replay-disk")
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
            val playerDir = File(processDir, UUID.randomUUID().toString()).apply { mkdirs() }
            val downloaded = requireNotNull(downloadNostrVideo(playerDir, videoUrl, client = client))
            assertArrayEquals(videoBytes, downloaded.readBytes())
            assertEquals(1, networkRequests.get())
            assertEquals(
                listOf(downloaded.canonicalFile),
                cacheRoot
                    .walkTopDown()
                    .filter(File::isFile)
                    .map(File::getCanonicalFile)
                    .toList(),
            )

            // Closing the player deletes its private directory; no plaintext replay copy may remain.
            assertTrue(playerDir.deleteRecursively())
            val remainingFiles = cacheRoot.walkTopDown().filter(File::isFile).toList()
            assertTrue("expected zero lingering video files, found $remainingFiles", remainingFiles.isEmpty())
            assertFalse(clearInactivePlaybackAndCheckRemaining(cacheRoot, File(cacheRoot, "no-backup")))

            // An open player still counts as active playback until its directory is removed.
            val activePlayerDir = File(processDir, UUID.randomUUID().toString()).apply { mkdirs() }
            requireNotNull(downloadNostrVideo(activePlayerDir, videoUrl, client = client))
            assertEquals(2, networkRequests.get())
            assertTrue(clearInactivePlaybackAndCheckRemaining(cacheRoot, File(cacheRoot, "no-backup")))
            assertTrue(activePlayerDir.deleteRecursively())
            assertFalse(clearInactivePlaybackAndCheckRemaining(cacheRoot, File(cacheRoot, "no-backup")))
        }

    /** Inactive cleanup flags a remaining camera capture without deleting it; full session cleanup deletes it. */
    @Test
    fun cameraOnlyCacheReportsResidualMediaOnInactiveCleanupAndIsRemovedByFullSessionWipe() {
        val cacheRoot = temporary.newFolder("camera-residual-media-check")
        val cameraDir = File(cacheRoot, MediaCacheDirs.CAMERA).apply { mkdirs() }
        val capture = File(cameraDir, "capture.jpg").apply { writeText("camera-plaintext") }

        assertTrue(
            "camera captures must count as unattributed residual media on inactive wipe",
            clearInactivePlaybackAndCheckRemaining(cacheRoot, File(cacheRoot, "no-backup")),
        )
        assertTrue("inactive cleanup must not delete unattributed camera captures", capture.isFile)

        wipeSessionAttachmentPlaintext(cacheRoot, File(cacheRoot, "no-backup")) { area, failure ->
            throw AssertionError("unexpected failure wiping $area", failure)
        }
        assertFalse("full session cleanup must delete camera captures", capture.exists())
        assertFalse(clearInactivePlaybackAndCheckRemaining(cacheRoot, File(cacheRoot, "no-backup")))
    }
}
