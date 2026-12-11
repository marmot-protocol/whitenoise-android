package dev.ipf.whitenoise.android.state

import android.graphics.Bitmap
import android.graphics.Color
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.PublicAvatarDiskCache
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.media.GiphySearchCache
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import dev.ipf.whitenoise.android.media.decodeGiphySearchResults
import dev.ipf.whitenoise.android.media.wipeSessionAttachmentPlaintext
import dev.ipf.whitenoise.android.ui.conversation.media.GiphyPreviewLoader
import dev.ipf.whitenoise.android.ui.conversation.media.RemoteGiphyByteCache
import dev.ipf.whitenoise.android.ui.conversation.nostr.downloadNostrVideo
import dev.ipf.whitenoise.android.ui.conversation.nostr.nostrVideoDirectory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression invariants for media-cache bandwidth reductions: GIPHY compact preview renditions
 * and shared picker/search caches, persistent public avatar/banner disk cache, and same-process
 * Nostr video replay caching.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class BandwidthMediaCacheInvariantsTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @After
    fun tearDown() {
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
        PublicAvatarDiskCache.clear()
        PublicAvatarDiskCache.attachDirectoryForTests(null)
    }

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

    @Test
    fun publicAvatarDiskCacheServesAcrossColdStartsAndWipesCleanly() =
        runBlocking {
            val cacheRoot = temporary.newFolder("cache-root")
            val diskDir = File(cacheRoot, dev.ipf.whitenoise.android.media.MediaCacheDirs.PUBLIC_AVATARS)
            PublicAvatarDiskCache.attachDirectoryForTests(diskDir)

            val png = solidPngBytes(64, 64)
            val fetches = AtomicInteger()
            AvatarImageLoader.attachProfileImageFetcher { _, _ ->
                fetches.incrementAndGet()
                png
            }

            val avatarUrl = "https://cdn.example/alice.jpg"
            val bannerUrl = "https://cdn.example/alice-banner.jpg"
            assertNotNull(AvatarImageLoader.load(avatarUrl, MediaTrustDomain.Unique))
            assertNotNull(AvatarImageLoader.loadBanner(bannerUrl, 1080, MediaTrustDomain.Unique))
            assertEquals(2, fetches.get())
            assertTrue(PublicAvatarDiskCache.residentBytes() > 0L)

            // Evict in-memory caches (as on memory trim / cold restart); disk cache serves with 0 refetches.
            AvatarImageLoader.trimMemory(PresentationMemoryTrim.EMPTY)
            assertNull(AvatarImageLoader.peek(avatarUrl))
            assertNotNull(AvatarImageLoader.load(avatarUrl, MediaTrustDomain.Unique))
            assertNotNull(AvatarImageLoader.loadBanner(bannerUrl, 1080, MediaTrustDomain.Unique))
            assertEquals("disk cache must serve both avatar and banner with zero refetches", 2, fetches.get())

            // Runtime clear (sign-out / account switch) wipes both memory and disk caches cleanly.
            AvatarImageLoader.clear()
            assertEquals(0L, PublicAvatarDiskCache.residentBytes())

            // Re-seed and verify session plaintext wipe also removes the public-avatars cache directory.
            assertNotNull(AvatarImageLoader.load(avatarUrl, MediaTrustDomain.Unique))
            assertTrue(PublicAvatarDiskCache.residentBytes() > 0L)
            val failures = mutableListOf<String>()
            wipeSessionAttachmentPlaintext(cacheRoot) { name, _ -> failures += name }
            assertTrue(failures.isEmpty())
            assertFalse(diskDir.exists())
            assertEquals(0L, PublicAvatarDiskCache.residentBytes())
        }

    @Test
    fun inFlightAvatarFetchFinishingAfterClearDoesNotRecreateDiskCache() =
        runBlocking {
            val cacheRoot = temporary.newFolder("clear-race-cache")
            val diskDir = File(cacheRoot, dev.ipf.whitenoise.android.media.MediaCacheDirs.PUBLIC_AVATARS)
            PublicAvatarDiskCache.attachDirectoryForTests(diskDir)

            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val png = solidPngBytes(64, 64)
            AvatarImageLoader.attachProfileImageFetcher { _, _ ->
                started.complete(Unit)
                release.await()
                png
            }

            GiphySearchCache.shared.put("cats", "en", emptyList())
            GiphyPreviewLoader.sharedCache.put("https://media.giphy.com/media/race/100w.webp", byteArrayOf(1, 2, 3))

            val inFlight =
                async {
                    AvatarImageLoader.load("https://cdn.example/in-flight-race.jpg", MediaTrustDomain.Unique)
                }
            started.await()
            AvatarImageLoader.clear()
            release.complete(Unit)
            inFlight.await()

            assertEquals(0L, PublicAvatarDiskCache.residentBytes())
            assertFalse(diskDir.exists())
            assertNull(GiphySearchCache.shared.get("cats", "en"))
            assertNull(GiphyPreviewLoader.sharedCache.get("https://media.giphy.com/media/race/100w.webp"))
        }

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

            // First player closes and deletes its own private directory.
            assertTrue(firstPlayerDir.deleteRecursively())

            // Second open for the same video hits the bounded session replay cache with 0 network bytes.
            val secondPlayerDir = File(processDir, UUID.randomUUID().toString()).apply { mkdirs() }
            val secondFile = requireNotNull(downloadNostrVideo(secondPlayerDir, videoUrl, client = client))
            assertArrayEquals(videoBytes, secondFile.readBytes())
            assertEquals(1, networkRequests.get())
        }

    private fun solidPngBytes(
        width: Int,
        height: Int,
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(24, 144, 212))
        return ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            out.toByteArray()
        }
    }
}
