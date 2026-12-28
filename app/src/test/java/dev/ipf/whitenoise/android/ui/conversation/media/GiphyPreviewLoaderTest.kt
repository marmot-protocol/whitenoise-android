package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import dev.ipf.whitenoise.android.media.sandbox.AnimationSessionControl
import dev.ipf.whitenoise.android.media.sandbox.IsolatedAnimationDrawable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.ref.WeakReference

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class GiphyPreviewLoaderTest {
    /** A tile seen again takes its bytes from memory instead of a second request. */
    @Test
    fun revisitedTilesReuseBytesWithinThePicker() =
        runTest {
            var requests = 0
            val bytes = byteArrayOf(1, 2, 3)
            val request = RemoteGiphyMedia.ImageRequest("https://media.giphy.com/media/cat/giphy.gif", "image/gif")
            val fetch: suspend (RemoteGiphyMedia.ImageRequest) -> ByteArray? = {
                requests++
                bytes
            }
            val loader = GiphyPreviewLoader(fetch = fetch)
            assertSame(bytes, loader.encodedBytes(request))
            assertSame(bytes, loader.encodedBytes(request))
            assertEquals(1, requests)
            assertSame(bytes, GiphyPreviewLoader(fetch = fetch).encodedBytes(request))
            assertEquals(2, requests)
        }

    @Test
    fun previewByteCacheEvictsOlderResponses() =
        runTest {
            var requests = 0
            val loader =
                GiphyPreviewLoader {
                    requests++
                    ByteArray(GIPHY_MAX_BODY_BYTES)
                }
            val media =
                (0..4).map {
                    RemoteGiphyMedia.ImageRequest("https://media.giphy.com/media/cat$it/giphy.gif", "image/gif")
                }
            media.forEach { assertEquals(GIPHY_MAX_BODY_BYTES, loader.encodedBytes(it)?.size) }
            assertEquals(5, requests)
            loader.encodedBytes(media.last())
            assertEquals(5, requests)
            loader.encodedBytes(media.first())
            assertEquals(6, requests)
        }

    /** A worker stream with only a first frame must never enable the send action. */
    @Test
    fun refusesAStalledAnimation() =
        runTest {
            val drawable = fixture()
            try {
                assertNull(captureGiphyPreview(drawable))
                assertNull(drawable.callback)
            } finally {
                drawable.close()
            }
        }

    /** Captured pixels survive worker retirement. */
    @Test
    fun loopOwnsItsPixelsAfterWorkerCloses() =
        runTest {
            val drawable = fixture(Color.BLUE)
            val preview =
                try {
                    requireNotNull(captureGiphyPreview(drawable))
                } finally {
                    drawable.close()
                }
            assertTrue(preview.fullLoop)
            assertEquals(listOf(Color.RED, Color.BLUE), preview.colors())
        }

    /** The drawable holds its callback weakly, so a collection must not end the loop at the frames already seen. */
    @Test
    fun aGarbageCollectionDoesNotCutTheLoopShort() =
        runTest {
            val loop = loopAcrossACollection(Color.BLUE, Color.GREEN)
            assertEquals(listOf(Color.RED, Color.BLUE, Color.GREEN), loop?.colors())
        }

    /** The same collection before the first change must not leave the tile on its two-frame proof. */
    @Test
    fun aGarbageCollectionBeforeTheFirstChangeStillGivesALoop() =
        runTest {
            val loop = loopAcrossACollection(Color.RED, Color.BLUE)
            assertEquals(listOf(Color.RED, Color.RED, Color.BLUE), loop?.colors())
        }

    /** A proof needs a frame that looks different, not only a second frame, and keeps just those two. */
    @Test
    fun proofStopsAtTheFirstFrameThatLooksDifferent() =
        runTest {
            val drawable = fixture(Color.RED, Color.BLUE, Color.GREEN)
            val preview =
                try {
                    requireNotNull(captureGiphyPreview(drawable, fullLoop = false))
                } finally {
                    drawable.close()
                }
            assertFalse(preview.fullLoop)
            assertEquals(listOf(Color.RED, Color.BLUE), preview.colors())
        }

    /** A GIF that starts with a pause is still proven when it moves within the sampling time. */
    @Test
    fun aLateChangeIsProven() = runTest { assertEquals(listOf(Color.RED, Color.BLUE), proofColors(REDS + Color.BLUE)) }

    /** A change that is gone before a sampler would look still proves the GIF, because every frame is compared. */
    @Test
    fun aBriefChangeIsProven() =
        runTest {
            val opening = List(3) { Color.RED }
            assertEquals(listOf(Color.RED, Color.BLUE), proofColors(opening + Color.BLUE + opening, BRIEF_FRAME_MS))
        }

    /** A long pause that fills the whole recording must not replace a moving proof with a still. */
    @Test
    fun aLoopThatShowsNoChangeLeavesTheProofInPlace() =
        runTest {
            val loader =
                loader { _, fullLoop ->
                    val drawable = fixture(*(REDS + Color.BLUE).toIntArray())
                    try {
                        captureGiphyPreview(drawable, fullLoop)
                    } finally {
                        drawable.close()
                    }
                }
            val shown = mutableListOf<List<Int>?>()
            loader.load(media(1)) { shown += it?.colors() }
            assertEquals(listOf(listOf(Color.RED, Color.BLUE)), shown)
            assertEquals(listOf(Color.RED, Color.BLUE), loader.recent(media(1))?.colors())
        }

    /** Frames that all look the same prove nothing, however many arrive. */
    @Test
    fun identicalFramesAreNoProof() = runTest { assertNull(proofColors(REDS)) }

    /** Every tile becomes sendable before any longer loop is recorded, and one recording runs at a time (#5949). */
    @Test
    fun allTilesAreProvenBeforeAnyLoopIsRecorded() =
        runTest {
            val tiles = (0..3).map(::media)
            val recorded = mutableListOf<String>()
            var running = 0
            val loader =
                loader { tile, fullLoop ->
                    assertEquals("One decoder process at a time", 1, ++running)
                    delay(RECORDING_MS)
                    running--
                    recorded += if (fullLoop) "loop" else "proof"
                    preview(fullLoop, tile)
                }
            val shown = tiles.map { mutableListOf<Boolean?>() }
            val jobs = tiles.mapIndexed { i, tile -> launch { loader.load(tile) { shown[i] += it?.fullLoop } } }
            jobs.joinAll()
            assertEquals(List(4) { "proof" } + List(4) { "loop" }, recorded)
            shown.forEach { assertEquals(listOf(false, true), it) }
        }

    /** A tile that appears while a longer loop records is proven at once, and the loop is recorded afterwards. */
    @Test
    fun aNewTileInterruptsARunningLoop() =
        runTest {
            var running = 0
            val loader =
                loader { tile, fullLoop ->
                    assertEquals("One decoder process at a time", 1, ++running)
                    try {
                        delay(if (fullLoop) LOOP_MS else RECORDING_MS)
                    } finally {
                        running--
                    }
                    preview(fullLoop, tile)
                }
            val first = mutableListOf<Boolean?>()
            val second = mutableListOf<Boolean?>()
            launch { loader.load(media(1)) { first += it?.fullLoop } }
            advanceTimeBy(RECORDING_MS + LOOP_MS / 2)
            assertEquals(listOf(false), first)
            launch { loader.load(media(2)) { second += it?.fullLoop } }
            advanceTimeBy(RECORDING_MS + 1)
            assertEquals("The new tile can be sent without waiting for the loop", listOf(false), second)
            advanceUntilIdle()
            assertEquals(listOf(false, true), first)
            assertEquals(listOf(false, true), second)
        }

    /** A slow recording keeps no download place, so the other tiles' bytes arrive meanwhile. */
    @Test
    fun aRunningRecordingDoesNotHoldUpDownloads() =
        runTest {
            val fetched = mutableListOf<String>()
            val recorder = CompletableDeferred<Unit>()
            val loader =
                loader(fetched) { tile, fullLoop ->
                    recorder.await()
                    preview(fullLoop, tile)
                }
            val jobs = (0..4).map { launch { loader.load(media(it)) {} } }
            runCurrent()
            assertEquals((0..4).map { media(it).url }, fetched)
            recorder.complete(Unit)
            jobs.joinAll()
            assertEquals("Waiting for a loop asks for nothing twice", 5, fetched.size)
        }

    /** A still or damaged GIF ends as unavailable, is recorded once, and lets the others get their loops. */
    @Test
    fun aGifThatCannotBeProvenStaysUnavailable() =
        runTest {
            var recordings = 0
            val loader =
                loader { tile, fullLoop ->
                    recordings++
                    preview(fullLoop, tile).takeUnless { tile == STILL }
                }
            val still = mutableListOf<GiphyPreview?>()
            val moving = mutableListOf<Boolean?>()
            listOf(
                launch { loader.load(media(STILL)) { still += it } },
                launch { loader.load(media(1)) { moving += it?.fullLoop } },
            ).joinAll()
            assertEquals(listOf(null), still)
            assertNull(loader.recent(media(STILL)))
            assertEquals(listOf(false, true), moving)
            assertEquals(3, recordings)
        }

    /** A tile whose longer loop fails keeps its two-frame proof, now and when it returns. */
    @Test
    fun aFailedLoopLeavesTheProofInPlace() =
        runTest {
            val loader = loader { tile, fullLoop -> preview(fullLoop, tile).takeUnless { fullLoop } }
            val shown = mutableListOf<Boolean?>()
            loader.load(media(1)) { shown += it?.fullLoop }
            loader.load(media(1)) { shown += it?.fullLoop }
            assertEquals(listOf(false, false), shown)
            assertEquals(false, loader.recent(media(1))?.fullLoop)
        }

    /** A tile that scrolls away while waiting stops holding back the others' loops. */
    @Test
    fun aTileThatLeavesNoLongerHoldsBackLoops() =
        runTest {
            val loader =
                loader(beforeFetch = { if (it == media(STILL).url) awaitCancellation() }) { tile, fullLoop ->
                    preview(fullLoop, tile)
                }
            val shown = mutableListOf<Boolean?>()
            val leaving = launch { loader.load(media(STILL)) {} }
            launch { loader.load(media(1)) { shown += it?.fullLoop } }
            runCurrent()
            assertEquals(listOf(false), shown)
            leaving.cancel()
            runCurrent()
            assertEquals(listOf(false, true), shown)
        }

    /** Returning to a tile shows its preview from memory without a download or a recording. */
    @Test
    fun aReturningTileReusesItsPreview() =
        runTest {
            val previews = giphyPreviewCache()
            var recordings = 0
            val fetched = mutableListOf<String>()
            val record: (Int, Boolean) -> GiphyPreview = { tile, fullLoop ->
                recordings++
                preview(fullLoop, tile)
            }
            loader(fetched, previews) { tile, fullLoop -> record(tile, fullLoop) }.load(media(1)) {}
            assertEquals(2, recordings)

            val returning = loader(fetched, previews) { tile, fullLoop -> record(tile, fullLoop) }
            val shown = mutableListOf<GiphyPreview?>()
            returning.load(media(1)) { shown += it }
            assertSame(returning.recent(media(1)), shown.single())
            assertEquals(2, recordings)
            assertEquals(1, fetched.size)
        }

    /** The cache stays within its size, drops the oldest preview first, and leaves a tile's frames usable. */
    @Test
    fun previewCacheIsBoundedAndNeverFreesAShownFrame() {
        val previews = listOf(Color.RED, Color.GREEN, Color.BLUE).map { solidPreview(it) }
        val cache = giphyPreviewCache(maxBytes = previews.first().byteCount * 2L)
        previews.forEachIndexed { i, preview -> cache.put("$i", preview, cache.generation) }
        assertNull(cache.get("0"))
        assertSame(previews[1], cache.get("1"))
        assertSame(previews[2], cache.get("2"))
        cache.trim(PresentationMemoryTrim.WARM)
        assertNull(cache.get("1"))
        assertSame(previews[2], cache.get("2"))
        cache.clear()
        assertNull(cache.get("2"))
        assertEquals(listOf(Color.RED, Color.GREEN, Color.BLUE), previews.map { it.colors().single() })
    }

    /** A loader whose downloads name their tile and whose recorder is [record], told which tile it records. */
    private fun loader(
        fetched: MutableList<String> = mutableListOf(),
        previews: GiphyPixelCache<GiphyPreview> = giphyPreviewCache(),
        beforeFetch: suspend (String) -> Unit = {},
        record: suspend (Int, Boolean) -> GiphyPreview?,
    ) = GiphyPreviewLoader(
        previews = previews,
        record = { bytes, fullLoop -> record(bytes.single().toInt(), fullLoop) },
        fetch = { request ->
            beforeFetch(request.url)
            fetched += request.url
            val number = request.url.substringAfter("/media/cat")
            byteArrayOf(number.substringBefore('/').toByte())
        },
    )

    /** The colors of the proof taken from a GIF that goes from red through [later], or null when there is none. */
    private suspend fun TestScope.proofColors(
        later: List<Int>,
        frameMs: Long = FRAME_MS,
    ): List<Int>? {
        val drawable = fixture(*later.toIntArray(), frameMs = frameMs)
        return try {
            captureGiphyPreview(drawable, fullLoop = false)?.colors()
        } finally {
            drawable.close()
        }
    }

    /** Records a loop of red, [first] and [second], with a garbage collection just before [second] arrives. */
    private suspend fun TestScope.loopAcrossACollection(
        first: Int,
        second: Int,
    ): GiphyPreview? {
        val drawable = fixture(first, second, beforeLaterFrame = ::collectGarbage)
        return try {
            captureGiphyPreview(drawable)
        } finally {
            drawable.close()
        }
    }

    /** Collects until an object that nothing holds is gone. */
    private fun collectGarbage() {
        val probe = WeakReference(Any())
        repeat(MAX_COLLECTIONS) {
            System.gc()
            if (probe.get() == null) return
            Thread.sleep(1)
        }
        error("Nothing was collected")
    }

    /** The nth GIF of a result page. */
    private fun media(tile: Int) = RemoteGiphyMedia("https://media.giphy.com/media/cat$tile/giphy.gif", null)

    /** A preview whose single frame is distinct per tile and stage. */
    private fun preview(
        fullLoop: Boolean,
        tile: Int,
    ) = GiphyPreview(solidPreview(Color.rgb(tile, 0, 0)).frames, fullLoop)

    /** A finished loop of one [color]. */
    private fun solidPreview(color: Int) = GiphyPreview(listOf(GiphyPreviewFrame(pixels(color).asImageBitmap(), 80L)))

    /** The color of each frame. */
    private fun GiphyPreview.colors() = frames.map { it.image.asAndroidBitmap().getPixel(0, 0) }

    /**
     * Supplies the real drawable with a red opening frame, then one worker-shaped frame per color in [later]. Each
     * arrives [frameMs] after the previous one, by default once the sampler of a loop has read that one.
     * [beforeLaterFrame] runs just before each of them except the first, which arrives as soon as playback starts.
     */
    private fun TestScope.fixture(
        vararg later: Int,
        frameMs: Long = FRAME_MS,
        beforeLaterFrame: () -> Unit = {},
    ): IsolatedAnimationDrawable {
        lateinit var drawable: IsolatedAnimationDrawable
        val session =
            object : AnimationSessionControl {
                /** Delivers the first later frame at once and the rest at the GIF's pace. */
                override fun play() {
                    later.firstOrNull()?.let { drawable.accept(pixels(it)) }
                    backgroundScope.launch {
                        later.drop(1).forEach {
                            delay(frameMs)
                            beforeLaterFrame()
                            drawable.accept(pixels(it))
                        }
                    }
                }

                override fun pause() = Unit

                override fun isOpen() = true

                override fun close() = Unit
            }
        drawable = IsolatedAnimationDrawable(pixels(Color.RED), session)
        return drawable
    }

    /** A small bitmap of one [color]. */
    private fun pixels(color: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return bitmap
    }

    private companion object {
        const val STILL = 0
        const val RECORDING_MS = 100L
        const val LOOP_MS = 1_500L
        const val FRAME_MS = 100L
        const val MAX_COLLECTIONS = 1_000

        /** Far shorter than the pause between two samples of a loop. */
        const val BRIEF_FRAME_MS = 10L

        /** More frames than a full loop keeps, all like the opening one. */
        val REDS = List(11) { Color.RED }
    }
}
