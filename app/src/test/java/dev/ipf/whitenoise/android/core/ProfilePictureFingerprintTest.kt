package dev.ipf.whitenoise.android.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import org.junit.After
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
import java.io.ByteArrayOutputStream
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ProfilePictureFingerprintTest {
    /** Clear the injected public, stored and banner fixtures between cases. */
    @After
    fun clearCache() = AvatarImageLoader.clear()

    /** A perceptual hash survives resizing and JPEG encoding of a distinct picture. */
    @Test
    fun matchesAResizedReencodedCopyButRejectsUnrelatedPixels() {
        val original = patternedBitmap(37)
        val resized = Bitmap.createScaledBitmap(original, 54, 54, true)
        val compressed = ByteArrayOutputStream()
        resized.compress(Bitmap.CompressFormat.JPEG, 82, compressed)
        val bytes = compressed.toByteArray()
        val copy = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)

        val fingerprint = requireNotNull(ProfilePictureFingerprint.from(original))
        assertTrue(fingerprint.resembles(requireNotNull(ProfilePictureFingerprint.from(copy))))
        assertFalse(fingerprint.resembles(requireNotNull(ProfilePictureFingerprint.from(patternedBitmap(38)))))
        assertFalse(original.isRecycled)
    }

    /** Pictures without distinct luminance edges cannot trigger a match. */
    @Test
    fun ignoresFlatAndMostlyTransparentPictures() {
        val flat = Bitmap.createBitmap(18, 18, Bitmap.Config.ARGB_8888)
        flat.eraseColor(Color.BLUE)
        assertNull(ProfilePictureFingerprint.from(flat))
        flat.eraseColor(Color.TRANSPARENT)
        flat.setPixel(8, 8, Color.WHITE)
        assertNull(ProfilePictureFingerprint.from(flat))
    }

    /** Small geometric icons lack enough independent contrast to distinguish their owners. */
    @Test
    fun ignoresSmallCenteredShapes() {
        for (inset in listOf(2, 3)) {
            val square = inset until 9 - inset
            val colors =
                IntArray(81) { pixel ->
                    if (pixel / 9 in square && pixel % 9 in square) Color.WHITE else Color.BLACK
                }
            val icon = Bitmap.createBitmap(colors, 9, 9, Bitmap.Config.ARGB_8888)
            assertNull(ProfilePictureFingerprint.from(icon))
        }
    }

    /** A softened edge counts once even when it spans multiple luminance steps. */
    @Test
    fun ignoresSoftEdgesOfSimpleIcons() {
        val monochrome = softenedSquare(Color.WHITE, Color.GRAY)
        val recolored = softenedSquare(Color.CYAN, Color.BLUE, clipCorner = true)
        assertNull(ProfilePictureFingerprint.from(monochrome))
        assertNull(ProfilePictureFingerprint.from(recolored))
    }

    /** Build the two-tone square fixtures that previously shared nearly all contrast steps. */
    private fun softenedSquare(
        fill: Int,
        edge: Int,
        clipCorner: Boolean = false,
    ): Bitmap {
        val colors =
            IntArray(81) { pixel ->
                val row = pixel / 9
                val column = pixel % 9
                when {
                    clipCorner && row == 2 && column == 2 -> Color.BLACK
                    row in 3..5 && column in 3..5 -> fill
                    row in 2..6 && column in 2..6 -> edge
                    else -> Color.BLACK
                }
            }
        return Bitmap.createBitmap(colors, 9, 9, Bitmap.Config.ARGB_8888)
    }

    /** A public avatar must still be resident under its own cache key. */
    @Test
    fun readsOnlyResidentPublicAvatarPixels() {
        val url = "https://example.test/lookalike"
        val stored = "marmot-avatar:lookalike"
        val pixels = patternedBitmap(37).asImageBitmap()
        AvatarImageLoader.putCachedBanner(url, 720, pixels)
        AvatarImageLoader.putCached(stored, pixels)
        assertNull(cachedProfilePictureFingerprint(url))
        assertNull(cachedProfilePictureFingerprint(stored))

        AvatarImageLoader.putCached(url, pixels)
        val first = requireNotNull(cachedProfilePictureFingerprint(url))
        AvatarImageLoader.putCached(url, patternedBitmap(38).asImageBitmap())
        val replacement = requireNotNull(cachedProfilePictureFingerprint(url))
        assertFalse(first.resembles(replacement))
        AvatarImageLoader.clear()
        assertNull(cachedProfilePictureFingerprint(url))
    }

    /** Inspection leaves display recency and hit metrics unchanged and releases evicted frames. */
    @Test
    fun readingPublicPixelsDoesNotPromoteThemInTheDisplayCache() {
        val bitmap = patternedBitmap(37)
        val image = bitmap.asImageBitmap()
        val cache = PartitionedProfileImageCache(bitmap.byteCount * 2, bitmap.byteCount)
        val first = "https://example.test/first"
        val second = "https://example.test/second"
        cache.put(first, image)
        cache.put(second, image)
        AvatarCacheDiagnostics.start()
        try {
            assertSame(image, cache.peekPublicAvatar(first))
            assertEquals(0L, AvatarCacheDiagnostics.snapshot().profile.hits)
            cache.put("https://example.test/third", image)
            assertNull(cache.peekPublicAvatar(first))
            assertSame(image, cache.peekPublicAvatar(second))

            val pictureRevision = AvatarCacheChanges.publicPictureRevision.value
            cache.trimMemory(PresentationMemoryTrim.EMPTY)
            assertNull(cache.peekPublicAvatar(second))
            assertNull(cache.peekPublicAvatar("https://example.test/third"))
            assertSame(pictureRevision, AvatarCacheChanges.publicPictureRevision.value)
        } finally {
            AvatarCacheDiagnostics.stop()
        }
    }

    /** Use a distinct block pattern with edges that survive downsampling. */
    private fun patternedBitmap(seed: Int): Bitmap {
        val random = Random(seed)
        val shades = List(81) { random.nextInt(8) * 32 }
        val colors =
            IntArray(90 * 90) { pixel ->
                val shade = shades[(pixel / 90 / 10) * 9 + (pixel % 90) / 10]
                Color.rgb(shade, shade, shade)
            }
        return Bitmap.createBitmap(colors, 90, 90, Bitmap.Config.ARGB_8888)
    }
}
