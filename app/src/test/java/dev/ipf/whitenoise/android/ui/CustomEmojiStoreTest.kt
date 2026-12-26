package dev.ipf.whitenoise.android.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import dev.ipf.whitenoise.android.core.twoFrameGif
import dev.ipf.whitenoise.android.media.ImageAnimationStatus
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodePolicy
import dev.ipf.whitenoise.android.state.assertNoPrivateMetadata
import dev.ipf.whitenoise.android.state.carriesXmpMarker
import dev.ipf.whitenoise.android.state.jpegWithPrivateMetadata
import dev.ipf.whitenoise.android.state.pngWithPrivateMetadata
import dev.ipf.whitenoise.android.state.readLocalEmojiArtwork
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class CustomEmojiStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private fun image(
        format: Bitmap.CompressFormat,
        width: Int = 4,
        height: Int = 4,
        color: Int = Color.RED,
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return ByteArrayOutputStream().also { bitmap.compress(format, 100, it) }.toByteArray()
    }

    @Test fun wideArtworkIsSampledByItsLongerEdge() {
        // A short edge under the bound must not stop sampling of the long edge.
        val decoded = decodeEmojiImage(image(Bitmap.CompressFormat.PNG, width = 4096, height = 100))!!
        assertTrue("width ${decoded.width}", decoded.width < 256)
        assertTrue("height ${decoded.height}", decoded.height in 1..100)
    }

    @Test fun codesKeepTheShortcodeAlphabet() {
        // Like the Linux client: `-` becomes `_`, anything else outside the alphabet is dropped.
        assertEquals("party_parrot2", sanitizeEmojiCode("Party-Parrot 2!"))
        assertEquals("a".repeat(64), sanitizeEmojiCode("A".repeat(70)))
        assertEquals("", sanitizeEmojiCode("🎉.:/"))
        assertEquals("party_parrotv2", emojiCodeForFileName("Party-Parrot.v2.PNG"))
        assertEquals("", emojiCodeForFileName(".gif"))
    }

    /** An uppercase extension is sendable like the sender reads it, and a legacy type is listed but not sendable. */
    @Test fun scanMatchesExtensionsCaseInsensitively() =
        runTest {
            val directory = folder.newFolder("emoji")
            directory.resolve("party.PNG").writeBytes(image(Bitmap.CompressFormat.PNG))
            directory.resolve("legacy.img").writeBytes(image(Bitmap.CompressFormat.PNG))
            val store = CustomEmojiStore(directory)
            store.load()
            assertEquals(listOf(":legacy:", ":party:"), store.emoji.entries.map { it.shortcode })
            assertEquals(listOf(":party:"), store.emoji.sendable.map { it.shortcode })
        }

    /** A valid legacy `.img` file stays loaded, renders, is not sendable, and can be removed. */
    @Test fun legacyImageFileStaysVisibleAndRemovable() =
        runTest {
            val directory = folder.newFolder("emoji")
            directory.resolve("old.img").writeBytes(image(Bitmap.CompressFormat.PNG))
            val store = CustomEmojiStore(directory).apply { load() }
            val legacy = store.emoji[":old:"]!!
            assertFalse(legacy.sendable)
            assertNull("load must not eagerly decode legacy artwork", legacy.cachedArtwork())
            assertTrue(requireNotNull(legacy.decodedArtwork()).width > 0)
            assertTrue(EmojiShortcodes.art(":old:", store.emoji, emptyMap()) is EmojiArt.Deferred)
            assertTrue(store.emoji.sendable.isEmpty())
            store.remove(":old:")
            assertTrue(store.emoji.entries.isEmpty())
            assertEquals(emptyList<String>(), directory.list()!!.toList())
        }

    /** A legacy file never shadows a sendable one of the same code, and removing the code deletes both. */
    @Test fun legacyFileDoesNotShadowTheSendableOneAndRemoveDeletesBoth() =
        runTest {
            val directory = folder.newFolder("emoji")
            directory.resolve("party.img").writeBytes(image(Bitmap.CompressFormat.PNG))
            directory.resolve("party.png").writeBytes(image(Bitmap.CompressFormat.PNG))
            val store = CustomEmojiStore(directory).apply { load() }
            assertEquals(listOf("party.png"), store.emoji.entries.map { it.file.name })
            assertTrue(store.emoji[":party:"]!!.sendable)
            store.remove(":party:")
            assertTrue(store.emoji.entries.isEmpty())
            assertEquals(emptyList<String>(), directory.list()!!.toList())
        }

    /** Saving over a legacy code replaces the legacy file with a sendable one. */
    @Test fun savingOverALegacyCodeReplacesIt() =
        runTest {
            val directory = folder.newFolder("emoji")
            directory.resolve("old.img").writeBytes(image(Bitmap.CompressFormat.PNG))
            val store = CustomEmojiStore(directory).apply { load() }
            assertEquals(CustomEmojiSaveResult.Saved, store.save("old", image(Bitmap.CompressFormat.PNG)))
            assertEquals(listOf("old.png"), directory.list()!!.toList())
            assertTrue(store.emoji[":old:"]!!.sendable)
        }

    @Test fun saveOverwritesTheSameCodeAndSurvivesReload() =
        runTest {
            val directory = folder.newFolder("emoji")
            val store = CustomEmojiStore(directory)
            assertEquals(CustomEmojiSaveResult.Saved, store.save("party", image(Bitmap.CompressFormat.PNG)))
            assertEquals(CustomEmojiSaveResult.Saved, store.save("party", image(Bitmap.CompressFormat.JPEG)))
            assertEquals(CustomEmojiSaveResult.Saved, store.save("cat", image(Bitmap.CompressFormat.WEBP_LOSSLESS)))
            assertEquals(listOf("cat.webp", "party.jpg"), directory.list()!!.sorted())
            val reloaded = CustomEmojiStore(directory).apply { load() }
            assertEquals(listOf(":cat:", ":party:"), reloaded.emoji.entries.map { it.shortcode })
            reloaded.remove(":party:")
            assertEquals(listOf(":cat:"), reloaded.emoji.entries.map { it.shortcode })
            assertEquals(listOf("cat.webp"), directory.list()!!.toList())
        }

    @Test fun rejectsNamesOutsideTheAlphabetOversizedFilesAndNonImages() =
        runTest {
            val directory = folder.newFolder("emoji")
            val store = CustomEmojiStore(directory)
            val png = image(Bitmap.CompressFormat.PNG)
            assertEquals(CustomEmojiSaveResult.InvalidName, store.save("", png))
            assertEquals(CustomEmojiSaveResult.InvalidName, store.save("Party", png))
            assertEquals(CustomEmojiSaveResult.InvalidName, store.save("../x", png))
            assertEquals(
                CustomEmojiSaveResult.TooLarge,
                store.save("big", png + ByteArray(CustomEmojiStore.MAX_BYTES + 1 - png.size)),
            )
            assertEquals(CustomEmojiSaveResult.NotAnImage, store.save("text", "hello".toByteArray()))
            assertEquals(emptyList<String>(), directory.list()!!.toList())
        }

    /** Loading skips a misnamed, an empty and an oversized file. */
    @Test fun misnamedEmptyAndOversizedFilesAreSkippedOnLoad() =
        runTest {
            val directory = folder.newFolder("emoji")
            val png = image(Bitmap.CompressFormat.PNG)
            directory.resolve("Upper.png").writeBytes(png)
            directory.resolve("empty.png").writeBytes(ByteArray(0))
            directory.resolve("big.png").writeBytes(png + ByteArray(CustomEmojiStore.MAX_BYTES + 1 - png.size))
            directory.resolve("ok.png").writeBytes(png)
            val store = CustomEmojiStore(directory).apply { load() }
            assertEquals(listOf(":ok:"), store.emoji.entries.map { it.shortcode })
        }

    /** The decoder refuses an image past its source bounds without saying why, so it stays listed but is not drawn. */
    @Test fun anImagePastTheSourceBoundsStaysListedWithoutArtwork() =
        runTest {
            val directory = folder.newFolder("emoji")
            directory.resolve("wide.png").writeBytes(
                image(Bitmap.CompressFormat.PNG, width = MediaDecodePolicy.MAX_SOURCE_EDGE + 1, height = 1),
            )
            val store = CustomEmojiStore(directory).apply { load() }
            val entry = store.emoji.entries.single()
            assertEquals(":wide:", entry.shortcode)
            assertEquals(null, entry.decodedArtwork())
        }

    /** A file the decoder cannot read stays listed and removable, but never hides a readable one of the same code. */
    @Test fun aFileWithoutAnInspectionAnswerStaysListedButNeverShadowsAnImage() =
        runTest {
            val directory = folder.newFolder("emoji")
            directory.resolve("broken.png").writeBytes("nope".toByteArray())
            directory.resolve("party.png").writeBytes("nope".toByteArray())
            directory.resolve("party.img").writeBytes(image(Bitmap.CompressFormat.PNG))
            val store = CustomEmojiStore(directory).apply { load() }
            assertEquals(listOf("broken.png", "party.img"), store.emoji.entries.map { it.file.name })
            store.remove(":broken:")
            assertEquals(listOf(":party:"), store.emoji.entries.map { it.shortcode })
        }

    /** An imported photo keeps no location or device metadata in the stored file, so every upload is clean. */
    @Test fun importedPhotoMetadataIsNotStored() =
        runTest {
            val directory = folder.newFolder("emoji")
            val store = CustomEmojiStore(directory)
            assertEquals(CustomEmojiSaveResult.Saved, store.save("photo", jpegWithPrivateMetadata(folder)))
            assertNoPrivateMetadata(directory.resolve("photo.jpg").readBytes())
            assertTrue(requireNotNull(store.emoji[":photo:"]!!.decodedArtwork()).width > 0)
        }

    /** PNG XMP (iTXt), text and eXIf chunks are dropped on import while the image still decodes. */
    @Test fun importedPngTextAndXmpChunksAreNotStored() =
        runTest {
            val directory = folder.newFolder("emoji")
            val store = CustomEmojiStore(directory)
            assertEquals(CustomEmojiSaveResult.Saved, store.save("tagged", pngWithPrivateMetadata()))
            val stored = directory.resolve("tagged.png").readBytes()
            assertFalse(stored.carriesXmpMarker())
            val text = String(stored, Charsets.ISO_8859_1)
            assertFalse(text.contains("iTXt") || text.contains("tEXt") || text.contains("eXIf"))
            assertTrue(requireNotNull(store.emoji[":tagged:"]!!.decodedArtwork()).width > 0)
        }

    /** A file stored before import was sanitized is cleaned when it is read for sending. */
    @Test fun previouslyStoredPhotoIsCleanedWhenRead() {
        val directory = folder.newFolder("emoji")
        directory.resolve("old.jpg").writeBytes(jpegWithPrivateMetadata(folder))
        assertNoPrivateMetadata(readLocalEmojiArtwork(directory, listOf(":old:")).single().bytes)
    }

    @Test fun staticPngStillSaves() =
        runTest {
            val directory = folder.newFolder("emoji")
            val saved = CustomEmojiStore(directory).save("flat", image(Bitmap.CompressFormat.PNG))
            assertEquals(CustomEmojiSaveResult.Saved, saved)
            val reloaded = CustomEmojiStore(directory).apply { load() }
            val flat = checkNotNull(reloaded.emoji[":flat:"])
            assertTrue(requireNotNull(flat.decodedArtwork()).width > 0)
        }

    /** A GIF animation loses its comment block but keeps both frames. */
    @Test fun animatedGifStaysAnimatedAndLosesItsComment() =
        runTest {
            val directory = folder.newFolder("emoji")
            val store = CustomEmojiStore(directory)
            assertEquals(CustomEmojiSaveResult.Saved, store.save("spin", twoFrameGif(comment = "private note")))
            val stored = directory.resolve("spin.gif").readBytes()
            assertEquals(ImageAnimationStatus.ANIMATED, MediaPipeline.imageAnimationStatus(stored))
            assertFalse(String(stored, Charsets.ISO_8859_1).contains("private note"))
        }

    /** Loading a directory indexes every valid emoji without decoding a single bitmap up front. */
    @Test fun loadIndexesSavedEmojiWithoutDecodingAnyBitmaps() =
        runTest {
            val directory = folder.newFolder("emoji")
            val png = image(Bitmap.CompressFormat.PNG, width = 32, height = 32)
            repeat(20) { idx -> directory.resolve("e_${"%02d".format(idx)}.png").writeBytes(png) }
            var decodeCalls = 0
            val store =
                CustomEmojiStore(
                    directory = directory,
                    decodeImage = { bytes, domain ->
                        decodeCalls += 1
                        decodeEmojiImage(bytes, domain)
                    },
                )
            store.load()
            assertEquals(20, store.emoji.entries.size)
            assertEquals("load must not decode bitmaps up front", 0, decodeCalls)
            assertEquals(0, store.cachedArtworkCount)
            assertEquals(0L, store.cachedArtworkBytes)

            val first = requireNotNull(store.emoji[":e_00:"])
            assertNull(first.cachedArtwork())
            assertNotNull(first.decodedArtwork())
            assertEquals(1, decodeCalls)
            assertEquals(1, store.cachedArtworkCount)
            assertTrue(store.cachedArtworkBytes > 0L)
            assertNotNull(first.cachedArtwork())

            // Second lookup hits the LRU cache without re-decoding.
            assertNotNull(first.decodedArtwork())
            assertEquals(1, decodeCalls)
        }

    /** The artwork cache enforces its byte budget via LRU eviction and trims cleanly on warm/empty trims. */
    @Test fun artworkCacheEnforcesByteBudgetAndTrimsOnWarmAndEmpty() =
        runTest {
            val directory = folder.newFolder("emoji")
            // Each 32x32 ARGB_8888 bitmap is 4096 bytes; budget 16384 bytes holds at most 4 entries.
            val png = image(Bitmap.CompressFormat.PNG, width = 32, height = 32)
            repeat(6) { idx -> directory.resolve("b_$idx.png").writeBytes(png) }
            val store = CustomEmojiStore(directory = directory, maxCacheBytes = 16L * 1024L)
            store.load()
            for (idx in 0 until 6) {
                assertNotNull(requireNotNull(store.emoji[":b_$idx:"]).decodedArtwork())
            }
            assertEquals(4, store.cachedArtworkCount)
            assertTrue(store.cachedArtworkBytes <= 16L * 1024L)
            assertNull("oldest entries must evict at budget ceiling", store.emoji[":b_0:"]!!.cachedArtwork())
            assertNull(store.emoji[":b_1:"]!!.cachedArtwork())
            assertNotNull(store.emoji[":b_5:"]!!.cachedArtwork())

            store.trimMemory(PresentationMemoryTrim.WARM)
            assertEquals(2, store.cachedArtworkCount)
            assertTrue(store.cachedArtworkBytes <= 8L * 1024L)
            // Duplicate warm trim is idempotent.
            store.trimMemory(PresentationMemoryTrim.WARM)
            assertEquals(2, store.cachedArtworkCount)

            store.trimMemory(PresentationMemoryTrim.EMPTY)
            assertEquals(0, store.cachedArtworkCount)
            assertEquals(0L, store.cachedArtworkBytes)
            assertEquals("metadata must survive trim", 6, store.emoji.entries.size)

            // Evicted emoji reloads cleanly from disk on demand.
            assertNotNull(requireNotNull(store.emoji[":b_0:"]).decodedArtwork())
            assertEquals(1, store.cachedArtworkCount)
        }

    /** Overwriting or removing an emoji immediately evicts stale pixels from the artwork cache. */
    @Test fun saveAndRemoveEvictStaleArtworkFromCache() =
        runTest {
            val directory = folder.newFolder("emoji")
            val store = CustomEmojiStore(directory)
            val redPng = image(Bitmap.CompressFormat.PNG, 16, 16, Color.RED)
            assertEquals(CustomEmojiSaveResult.Saved, store.save("party", redPng))
            val firstEntry = requireNotNull(store.emoji[":party:"])
            val red = requireNotNull(firstEntry.decodedArtwork())
            assertEquals(Color.RED, red.asAndroidBitmap().getPixel(8, 8))
            assertEquals(1, store.cachedArtworkCount)

            val bluePng = image(Bitmap.CompressFormat.PNG, 16, 16, Color.BLUE)
            assertEquals(CustomEmojiSaveResult.Saved, store.save("party", bluePng))
            assertEquals("overwriting must evict replaced artwork key", 0, store.cachedArtworkCount)
            val replacedEntry = requireNotNull(store.emoji[":party:"])
            val blue = requireNotNull(replacedEntry.decodedArtwork())
            assertEquals(Color.BLUE, blue.asAndroidBitmap().getPixel(8, 8))

            store.remove(":party:")
            assertEquals("removing must evict cached artwork", 0, store.cachedArtworkCount)
            assertEquals(0L, store.cachedArtworkBytes)
        }

    /** An in-flight decode started before a memory trim must not repopulate the trimmed cache. */
    @Test fun inFlightDecodeStartedBeforeTrimDoesNotRepopulateCache() =
        runTest {
            val directory = folder.newFolder("emoji")
            directory.resolve("slow.png").writeBytes(image(Bitmap.CompressFormat.PNG, 16, 16))
            val decodeEntered = CountDownLatch(1)
            val releaseDecode = CompletableDeferred<Unit>()
            val store =
                CustomEmojiStore(
                    directory = directory,
                    decodeImage = { bytes, domain ->
                        decodeEntered.countDown()
                        kotlinx.coroutines.runBlocking { releaseDecode.await() }
                        decodeEmojiImage(bytes, domain)
                    },
                )
            store.load()
            val entry = requireNotNull(store.emoji[":slow:"])
            val loading = async(Dispatchers.Default) { entry.decodedArtwork() }
            assertTrue("decode did not start in time", decodeEntered.await(5, TimeUnit.SECONDS))
            store.trimMemory(PresentationMemoryTrim.EMPTY)
            releaseDecode.complete(Unit)
            assertNotNull("active caller still receives its decoded bitmap", loading.await())
            assertEquals("trimmed cache must stay empty after stale decode finishes", 0, store.cachedArtworkCount)
            assertEquals(0L, store.cachedArtworkBytes)
        }
}

/** Decodes this entry's artwork through its store's bounded cache, as a rendered emoji surface would. */
internal suspend fun CustomEmoji.decodedArtwork(): ImageBitmap? =
    when (val current = art) {
        is EmojiArt.Decoded -> current.image
        is EmojiArt.Deferred -> current.load()
        is EmojiArt.Bundled -> null
    }

/** This entry's artwork if its store already holds it decoded, without reading the file. */
internal fun CustomEmoji.cachedArtwork(): ImageBitmap? =
    when (val current = art) {
        is EmojiArt.Decoded -> current.image
        is EmojiArt.Deferred -> current.peek()
        is EmojiArt.Bundled -> null
    }
