package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLegacyBitmap
import java.io.IOException
import java.io.OutputStream
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Whatever a file holds, the browser gets a picture this app encoded from pixels, or nothing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HtmlPictureDecoderTest {
    /** Puts the shared test decoder back. */
    @After fun restoreDecoder() = IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)

    /** Decodes one picture that belongs to nothing else. */
    private suspend fun HtmlPictureDecoder.show(bytes: ByteArray) = decode(bytes, MediaTrustDomain.Unique)

    /** Each format becomes a picture without any bytes of the original. */
    @Test fun everyRasterFormatIsEncodedAgain() =
        runTest {
            val marker = "sender-metadata".toByteArray()
            val samples =
                mapOf(
                    "png" to testPicture(Bitmap.CompressFormat.PNG) + marker,
                    "jpeg" to testPicture(Bitmap.CompressFormat.JPEG) + marker,
                    // The decoder already refuses a GIF or WebP with anything after its end.
                    "gif" to Base64.getDecoder().decode(GIF),
                    "webp" to testPicture(Bitmap.CompressFormat.WEBP_LOSSLESS),
                )
            for ((name, sample) in samples) {
                val shown = checkNotNull(HtmlPictureDecoder(1).show(sample)) { name }
                assertNotNull(name, BitmapFactory.decodeByteArray(shown.bytes, 0, shown.bytes.size))
                assertFalse(name, String(marker) in String(shown.bytes, Charsets.ISO_8859_1))
            }
            val opaque = HtmlPictureDecoder(1).show(testPicture(Bitmap.CompressFormat.PNG))
            assertEquals("image/jpeg", opaque?.mimeType)
            val seeThrough = HtmlPictureDecoder(1).show(testPicture(Bitmap.CompressFormat.PNG, color = 0x40FF0000))
            assertEquals("image/webp", seeThrough?.mimeType)
        }

    /** Input the decoder must not accept gives no picture and no error. */
    @Test fun damagedVectorAndOversizedPicturesAreLeftOut() =
        runTest {
            val decoder = HtmlPictureDecoder(4)
            val svg =
                "<svg xmlns='http://www.w3.org/2000/svg' width='4' height='4'>" +
                    "<image href='https://a.example/'/></svg>"
            assertNull(decoder.show(svg.toByteArray()))
            assertNull(decoder.show("<script>x</script>".toByteArray()))
            assertNull(decoder.show(testPicture(Bitmap.CompressFormat.PNG).copyOf(20)))
            assertNull(decoder.show(byteArrayOf()))
            val good = testPicture(Bitmap.CompressFormat.PNG)
            assertNull(decoder.show(good.copyOf(HTML_PICTURE_MAX_BYTES + 1)))
            assertNotNull("a bad picture costs only itself", decoder.show(good))
        }

    /** More pictures on a page mean smaller ones, up to one total for the output. */
    @Test fun picturesShareThePagesPixelsAndOutput() =
        runTest {
            val large = testPicture(Bitmap.CompressFormat.PNG, edge = 2500)
            for ((count, edge) in mapOf(1 to 2048, 64 to 707)) {
                val shown = checkNotNull(HtmlPictureDecoder(count).show(large))
                val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(shown.bytes, 0, shown.bytes.size, size)
                assertTrue("$count: ${size.outWidth}", size.outWidth in 1..edge)
            }
            val size = checkNotNull(HtmlPictureDecoder(1).show(large)).bytes.size
            val output = LimitedOutput(size - 1)
            assertThrows(IOException::class.java) { output.write(ByteArray(size)) }
            assertEquals("the encoder is stopped, not measured afterwards", 0, output.size())
            assertNull(HtmlPictureDecoder(1, used = 16 * 1024 * 1024 - size + 1).show(large))
            assertNotNull(HtmlPictureDecoder(1, used = 16 * 1024 * 1024 - size).show(large))
            val full = HtmlPictureDecoder(1, used = 16 * 1024 * 1024)
            assertNull(full.show(testPicture(Bitmap.CompressFormat.PNG)))
            assertFalse("an output limit is a completed omission", full.missed)
        }

    /** Time spent on one picture is gone for the next. */
    @Test fun thePageHasOneTimeLimit() =
        runTest {
            var now = 0L
            install { bytes, edge ->
                now += TimeUnit.SECONDS.toNanos(8)
                TestMediaDecodeTransport.decode(bytes, edge, true, 0)
            }
            val decoder = HtmlPictureDecoder(3, nanoTime = { now })
            val picture = testPicture(Bitmap.CompressFormat.PNG)
            assertNotNull(decoder.show(picture))
            assertNotNull(decoder.show(picture))
            assertNull("16 of 15 seconds are used", decoder.show(picture))
            assertEquals("a late picture must not even start", TimeUnit.SECONDS.toNanos(16), now)
        }

    /** A picture finished by the encoder after the timeout was never delivered for the still. */
    @Test
    @Config(shadows = [SlowPictureEncoding::class])
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    fun anEncodedPictureDiscardedAtTheDeadlineIsMissed() =
        runTest {
            SlowPictureEncoding.finished = false
            install { _, _ -> Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888) }
            val decoder = HtmlPictureDecoder(1)

            val gif = Base64.getDecoder().decode(GIF)
            val picture = decoder.decode(gif, MediaTrustDomain.Unique, ENCODING_TIMEOUT_MILLIS)

            assertTrue("The encoder reached its return after the deadline", SlowPictureEncoding.finished)
            assertNull(picture)
            assertTrue("Reopen the file to retry a picture discarded by the timeout", decoder.missed)
        }

    /** The page survives a picture that does not fit in memory. */
    @Test fun runningOutOfMemoryCostsOnePicture() =
        runTest {
            var calls = 0
            install { bytes, edge ->
                if (calls++ < 2) throw OutOfMemoryError()
                TestMediaDecodeTransport.decode(bytes, edge, true, 0)
            }
            val decoder = HtmlPictureDecoder(2)
            val picture = testPicture(Bitmap.CompressFormat.PNG)
            assertNull(decoder.show(picture))
            assertNotNull(decoder.show(picture))
        }

    /** Installs a decoder that answers with [decode]. */
    private fun install(decode: (ByteArray, Int) -> Bitmap?) =
        IsolatedMediaDecoder.installTestTransport(
            object : MediaDecodeTransport by TestMediaDecodeTransport {
                override fun decode(
                    bytes: ByteArray,
                    edge: Int,
                    oriented: Boolean,
                    operation: Int,
                ) = decode(bytes, edge)
            },
        )

    @Implements(Bitmap::class)
    class SlowPictureEncoding : ShadowLegacyBitmap() {
        @Implementation
        override fun compress(
            format: Bitmap.CompressFormat,
            quality: Int,
            stream: OutputStream,
        ): Boolean {
            // Bitmap encoding is synchronous. Finish after the deadline to exercise late result delivery.
            Thread.sleep(ENCODING_TIMEOUT_MILLIS + 250)
            stream.write(1)
            finished = true
            return true
        }

        companion object {
            @Volatile var finished = false
        }
    }

    private companion object {
        const val ENCODING_TIMEOUT_MILLIS = 2_000L
        const val GIF = "R0lGODlhAQABAPAAAP8AAAAAACH5BAAAAAAALAAAAAABAAEAAAICRAEAOw=="
    }
}

/** An encoded square of one [color]. */
internal fun testPicture(
    format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG,
    edge: Int = 8,
    color: Int = android.graphics.Color.RED,
): ByteArray {
    val bitmap = Bitmap.createBitmap(edge, edge, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    return java.io
        .ByteArrayOutputStream()
        .also { bitmap.compress(format, 90, it) }
        .toByteArray()
}
