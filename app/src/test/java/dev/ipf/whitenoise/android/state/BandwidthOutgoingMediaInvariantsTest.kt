package dev.ipf.whitenoise.android.state

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.camera.video.Quality
import dev.ipf.whitenoise.android.media.GroupImageDraftProcessor
import dev.ipf.whitenoise.android.media.IdentityAvatarSizing
import dev.ipf.whitenoise.android.media.IdentityImageCrop
import dev.ipf.whitenoise.android.media.ImageSearchCache
import dev.ipf.whitenoise.android.media.ImageSearchResult
import dev.ipf.whitenoise.android.media.ProfilePictureDraftProcessor
import dev.ipf.whitenoise.android.media.renderIdentityImageDraft
import dev.ipf.whitenoise.android.ui.conversation.media.cameraVideoEncodingSpec
import dev.ipf.whitenoise.android.ui.conversation.media.resolveCameraMediaQuality
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression invariants for outgoing media bandwidth reductions: right-sized 640px identity
 * avatars (keeping banners wide), monotonic MediaQuality-driven camera video bitrate caps,
 * and bounded web image-search result caching.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class BandwidthOutgoingMediaInvariantsTest {
    @Test
    fun identityAvatarsCapTo640PxWhileBannersRetain1536PxCeiling() =
        runBlocking {
            val largeSquare = texturedJpegBytes(2400, 2400)
            val croppedProfile =
                renderIdentityImageDraft(largeSquare, IdentityImageCrop.Centered, MediaQuality.Standard)
            val groupDraft = GroupImageDraftProcessor.fromGroupBytes(largeSquare, sourceUrl = null)
            val profileBytesDraft = ProfilePictureDraftProcessor.fromBytes(largeSquare, sourceUrl = null)
            val bannerDraft = GroupImageDraftProcessor.fromBytes(largeSquare, sourceUrl = null)

            val croppedBitmap = decode(croppedProfile.plaintext)
            val groupBitmap = decode(groupDraft.plaintext)
            val profileBitmap = decode(profileBytesDraft.plaintext)
            val bannerBitmap = decode(bannerDraft.plaintext)

            assertEquals(IdentityAvatarSizing.AVATAR_MAX_EDGE_PX, croppedBitmap.width)
            assertEquals(IdentityAvatarSizing.AVATAR_MAX_EDGE_PX, croppedBitmap.height)
            assertEquals(IdentityAvatarSizing.AVATAR_MAX_EDGE_PX, groupBitmap.width)
            assertEquals(IdentityAvatarSizing.AVATAR_MAX_EDGE_PX, profileBitmap.width)
            assertEquals(IdentityAvatarSizing.BANNER_MAX_EDGE_PX, bannerBitmap.width)
            assertTrue(
                "right-sized 640px avatar must be dramatically smaller than 1536px banner",
                croppedProfile.plaintext.size * 3 < bannerDraft.plaintext.size,
            )
        }

    @Test
    fun cameraVideoEncodingPolicyFollowsMediaQualityMonotonically() {
        val low = cameraVideoEncodingSpec(MediaQuality.Low)
        val standard = cameraVideoEncodingSpec(MediaQuality.Standard)
        val high = cameraVideoEncodingSpec(MediaQuality.High)
        val original = cameraVideoEncodingSpec(MediaQuality.Original)

        assertEquals(Quality.SD, low.preferredQuality)
        assertEquals(Quality.HD, standard.preferredQuality)
        assertEquals(Quality.FHD, high.preferredQuality)
        assertEquals(Quality.HIGHEST, original.preferredQuality)

        assertTrue(requireNotNull(low.targetBitrateBps) < requireNotNull(standard.targetBitrateBps))
        assertTrue(requireNotNull(standard.targetBitrateBps) < requireNotNull(high.targetBitrateBps))
        assertNull(original.targetBitrateBps)
    }

    @Test
    fun imageSearchCacheReusesNormalizedQueriesAndExpiresAfterTtl() {
        var now = 1_000L
        val cache = ImageSearchCache(ttlMillis = 60_000L, maxEntries = 2, nowMillis = { now })
        val hits =
            listOf(
                ImageSearchResult(
                    imageUrl = "https://images.example/1.jpg",
                    thumbnailUrl = "https://images.example/1-thumb.jpg",
                    sourceHost = "images.example",
                    dimensionsLabel = "640x640",
                    title = "Mountains",
                ),
            )
        cache.put("  Mountains ", hits)
        assertSame(hits, cache.get("mountains"))
        now += 60_000L
        assertNull(cache.get("mountains"))
    }

    @Test
    fun imageSearchCacheDeduplicatesConcurrentLoadsAndReleasesFailedLoads() =
        runBlocking {
            val cache = ImageSearchCache(ttlMillis = 60_000L, maxEntries = 8, nowMillis = { 1_000L })
            val fetches = AtomicInteger()
            val gate = CompletableDeferred<Unit>()
            val expected =
                listOf(
                    ImageSearchResult(
                        imageUrl = "https://images.example/2.jpg",
                        thumbnailUrl = "https://images.example/2-thumb.jpg",
                        sourceHost = "images.example",
                        dimensionsLabel = "640x640",
                        title = "Forest",
                    ),
                )

            val results =
                (1..4).map {
                    async {
                        cache.getOrLoad("  Forest ") {
                            fetches.incrementAndGet()
                            gate.await()
                            expected
                        }
                    }
                }
            gate.complete(Unit)
            assertEquals(List(4) { expected }, results.awaitAll())
            assertEquals(1, fetches.get())

            // A failed load must not poison retries for the same query.
            val retryResult =
                runCatching {
                    cache.getOrLoad("ocean") { error("transient") }
                }
            assertTrue(retryResult.isFailure)
            assertEquals(expected, cache.getOrLoad("ocean") { expected })
        }

    @Test
    fun imageSearchCacheWaiterTakesOverWhenOwnerIsCancelled() =
        runBlocking {
            val cache = ImageSearchCache(ttlMillis = 60_000L, maxEntries = 8, nowMillis = { 1_000L })
            val ownerStarted = CompletableDeferred<Unit>()
            val ownerGate = CompletableDeferred<Unit>()
            val attempts = AtomicInteger()
            val expected =
                listOf(
                    ImageSearchResult(
                        imageUrl = "https://images.example/3.jpg",
                        thumbnailUrl = "https://images.example/3-thumb.jpg",
                        sourceHost = "images.example",
                        dimensionsLabel = "640x640",
                        title = "Sunset",
                    ),
                )

            val owner =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    cache.getOrLoad("sunset") {
                        if (attempts.incrementAndGet() == 1) {
                            ownerStarted.complete(Unit)
                            ownerGate.await()
                        }
                        expected
                    }
                }
            ownerStarted.await()

            val waiter =
                async(start = CoroutineStart.UNDISPATCHED) {
                    cache.getOrLoad("  SUNSET ") {
                        attempts.incrementAndGet()
                        expected
                    }
                }
            owner.cancel()
            owner.join()

            assertEquals(expected, waiter.await())
            assertEquals(2, attempts.get())
        }

    /** Verifies clearing ImageSearchCache evicts entries and prevents an in-flight search from refilling it. */
    @Test
    fun imageSearchCacheClearEvictsEntriesAndPreventsInFlightRefill() =
        runBlocking {
            val cache = ImageSearchCache(ttlMillis = 60_000L, maxEntries = 4, nowMillis = { 1_000L })
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val expected =
                listOf(
                    ImageSearchResult(
                        thumbUrl = "https://images.example/t.jpg",
                        fullUrl = "https://images.example/f.jpg",
                        sourceHost = "images.example",
                        dimensionsLabel = "640x640",
                        title = "Forest",
                    ),
                )

            val inFlight =
                async(start = CoroutineStart.UNDISPATCHED) {
                    cache.getOrLoad("forest") {
                        calls.incrementAndGet()
                        started.complete(Unit)
                        release.await()
                        expected
                    }
                }
            started.await()
            cache.clear()
            release.complete(Unit)
            assertEquals(expected, inFlight.await())

            // The late completion must not have repopulated the cleared cache, so the next load fetches again.
            assertEquals(
                expected,
                cache.getOrLoad("forest") {
                    calls.incrementAndGet()
                    expected
                },
            )
            assertEquals(2, calls.get())
        }

    @Test
    fun resolveCameraMediaQualityReadsPersistedHostPreferenceWhenUninitialized() {
        val context = RuntimeEnvironment.getApplication().applicationContext
        val prefs = context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
        prefs.edit().putString("media_quality", MediaQuality.Low.preferenceValue).commit()
        try {
            assertEquals(MediaQuality.Low, resolveCameraMediaQuality(context))
        } finally {
            prefs.edit().remove("media_quality").commit()
        }
    }

    private fun decode(bytes: ByteArray): Bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))

    private fun texturedJpegBytes(
        width: Int,
        height: Int,
    ): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height)
        var state = 0x12345678
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                state = state xor (state shl 13)
                state = state xor (state ushr 17)
                state = state xor (state shl 5)
                val r = ((x * 255 / width) + (state and 0x3f)).coerceIn(0, 255)
                val g = ((y * 255 / height) + ((state ushr 8) and 0x3f)).coerceIn(0, 255)
                val b = (((x xor y) and 0xff) + ((state ushr 16) and 0x3f)).coerceIn(0, 255)
                pixels[row + x] = Color.rgb(r, g, b)
            }
        }
        bmp.setPixels(pixels, 0, width, 0, 0, width, height)
        return ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
            bmp.recycle()
            out.toByteArray()
        }
    }
}
