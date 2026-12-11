package dev.ipf.whitenoise.android.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import dev.ipf.whitenoise.android.media.editor.NormalizedRect
import dev.ipf.whitenoise.android.media.editor.PhotoEditRecipe
import dev.ipf.whitenoise.android.media.editor.PhotoEditorRenderResult
import dev.ipf.whitenoise.android.media.editor.PhotoEditorRenderer
import dev.ipf.whitenoise.android.state.MediaQuality
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OutgoingJpegPassthroughTest {
    @get:Rule
    val temporary = TemporaryFolder()

    /** Verifies local URI and unedited PhotoEditorRenderer avoid JPEG re-encode inflation and strip metadata. */
    @Test
    fun compactUprightLocalJpegAvoidsReencodeInflationAndStripsPrivateMetadata() =
        runTest {
            val baseCompact = encodeTestJpeg(width = 320, height = 240, quality = 45)
            val secretMarker = "PRIVATE-GPS-EXIF-CANARY-42"
            val sourceWithMetadata = injectComSegment(baseCompact, secretMarker)
            val strippedExpected = requireNotNull(stripJpegMetadata(sourceWithMetadata))

            val directReencoded = encodeReencodedControl(sourceWithMetadata, quality = 92)
            assertTrue(
                "test fixture must bloat on Q92 re-encode (${strippedExpected.size} vs ${directReencoded.size})",
                strippedExpected.size < directReencoded.size,
            )

            // Local content URI path uses single-read passthrough and strips private metadata.
            val file = temporary.newFile("compact-local.jpg").apply { writeBytes(sourceWithMetadata) }
            val resolver = RuntimeEnvironment.getApplication().contentResolver
            val uriResult =
                requireNotNull(
                    MediaPipeline.readDownscaledJpeg(resolver, Uri.fromFile(file), maxEdgePx = 2048, quality = 92),
                )
            assertArrayEquals(strippedExpected, uriResult.bytes)
            assertFalse(
                "COM metadata must be stripped",
                uriResult.bytes.toString(StandardCharsets.ISO_8859_1).contains(secretMarker),
            )

            // PhotoEditorRenderer unedited path avoids Q92 bloat on local photo picks.
            val renderer = PhotoEditorRenderer(renderDispatcher = UnconfinedTestDispatcher())
            val rendered = renderer.render(sourceWithMetadata, PhotoEditRecipe.Original, MediaQuality.High)
            assertTrue(rendered is PhotoEditorRenderResult.Success)
            val image = (rendered as PhotoEditorRenderResult.Success).image
            assertArrayEquals(strippedExpected, image.bytes)
            assertEquals("image/jpeg", image.mediaType)
            assertFalse(image.bytes.toString(StandardCharsets.ISO_8859_1).contains(secretMarker))

            // Remote byte-array path (web image search) always re-encodes pixels rather than passing through.
            val remoteReencoded =
                requireNotNull(
                    MediaPipeline.readDownscaledJpeg(sourceWithMetadata, maxEdgePx = 2048, quality = 92),
                )
            assertFalse(remoteReencoded.bytes.contentEquals(strippedExpected))
            assertTrue(remoteReencoded.bytes.size > strippedExpected.size)
        }

    /** Verifies local URI files exceeding the single-read cap fall back cleanly to streaming re-encode. */
    @Test
    fun localUriOverPassthroughCapFallsBackToStreamingReencode() {
        val compact = encodeTestJpeg(width = 320, height = 240, quality = 45)
        val stripped = requireNotNull(stripJpegMetadata(compact))
        val file = temporary.newFile("over-cap.jpg").apply { writeBytes(compact) }
        val resolver = RuntimeEnvironment.getApplication().contentResolver

        val result =
            requireNotNull(
                readLocalDownscaledJpeg(
                    contentResolver = resolver,
                    uri = Uri.fromFile(file),
                    maxEdgePx = 2048,
                    quality = 92,
                    domain = MediaTrustDomain.Unique,
                    maxPassthroughSourceBytes = compact.size - 1,
                ),
            )
        assertFalse(result.bytes.contentEquals(stripped))
        assertEquals(320, result.width)
        assertEquals(240, result.height)
    }

    /** Verifies a high-quality source still prefers the smaller re-encoded output at Low quality. */
    @Test
    fun highQualityJpegUsesSmallerReencodedOutputAtLowerQuality() {
        val highQualitySource = encodeTestJpeg(width = 320, height = 240, quality = 100)
        val strippedSource = requireNotNull(stripJpegMetadata(highQualitySource))
        val file = temporary.newFile("high-q.jpg").apply { writeBytes(highQualitySource) }
        val resolver = RuntimeEnvironment.getApplication().contentResolver

        val lowQuality =
            requireNotNull(
                MediaPipeline.readDownscaledJpeg(resolver, Uri.fromFile(file), maxEdgePx = 1024, quality = 50),
            )
        assertTrue(
            "Low-quality re-encode should shrink Q100 source (${lowQuality.bytes.size} vs ${strippedSource.size})",
            lowQuality.bytes.size < strippedSource.size,
        )
    }

    /** Verifies oversized local JPEGs still downscale and decode to the bounded target dimensions. */
    @Test
    fun oversizedJpegStillDownscalesToMaxEdge() {
        val largeCompact = encodeTestJpeg(width = 640, height = 480, quality = 45)
        val stripped = requireNotNull(stripJpegMetadata(largeCompact))
        val file = temporary.newFile("oversized.jpg").apply { writeBytes(largeCompact) }
        val resolver = RuntimeEnvironment.getApplication().contentResolver

        val downscaled =
            requireNotNull(
                MediaPipeline.readDownscaledJpeg(resolver, Uri.fromFile(file), maxEdgePx = 320, quality = 92),
            )
        assertFalse(downscaled.bytes.contentEquals(stripped))
        val decoded = requireNotNull(BitmapFactory.decodeByteArray(downscaled.bytes, 0, downscaled.bytes.size))
        try {
            assertEquals(320, decoded.width)
            assertEquals(240, decoded.height)
        } finally {
            decoded.recycle()
        }
    }

    /** Verifies rotated EXIF JPEGs bake pixel orientation into decoded bytes instead of passing through. */
    @Test
    fun rotatedExifJpegDoesNotUseStrippedPassthrough() {
        val compact = encodeTestJpeg(width = 240, height = 120, quality = 45)
        val rotated = injectExifOrientation(compact, orientation = 6)
        val stripped = requireNotNull(stripJpegMetadata(rotated))
        val file = temporary.newFile("rotated.jpg").apply { writeBytes(rotated) }
        val resolver = RuntimeEnvironment.getApplication().contentResolver

        val result =
            requireNotNull(
                MediaPipeline.readDownscaledJpeg(resolver, Uri.fromFile(file), maxEdgePx = 2048, quality = 92),
            )
        assertFalse(result.bytes.contentEquals(stripped))
        val decoded = requireNotNull(BitmapFactory.decodeByteArray(result.bytes, 0, result.bytes.size))
        try {
            // Orientation 6 (90° CW) must be baked into output pixels as 120x240.
            assertEquals(120, decoded.width)
            assertEquals(240, decoded.height)
        } finally {
            decoded.recycle()
        }
    }

    /** Verifies cropped recipes in PhotoEditorRenderer output cropped pixels and never pass through source bytes. */
    @Test
    fun croppedRecipeInPhotoEditorNeverUsesSourcePassthrough() =
        runTest {
            val compact = encodeTestJpeg(width = 320, height = 240, quality = 45)
            val stripped = requireNotNull(stripJpegMetadata(compact))
            val renderer = PhotoEditorRenderer(renderDispatcher = UnconfinedTestDispatcher())
            val cropped =
                renderer.render(
                    compact,
                    PhotoEditRecipe(crop = NormalizedRect(0.1f, 0.1f, 0.9f, 0.9f)),
                    MediaQuality.High,
                )
            assertTrue(cropped is PhotoEditorRenderResult.Success)
            val image = (cropped as PhotoEditorRenderResult.Success).image
            assertFalse(image.bytes.contentEquals(stripped))
            val decoded = requireNotNull(BitmapFactory.decodeByteArray(image.bytes, 0, image.bytes.size))
            try {
                assertTrue(decoded.width < 320 && decoded.height < 240)
            } finally {
                decoded.recycle()
            }
        }

    /** Verifies non-JPEG PNG inputs still re-encode to JPEG instead of bypassing compression. */
    @Test
    fun pngSourceStillReencodesToJpeg() {
        val bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.CYAN)
        val pngBytes =
            try {
                ByteArrayOutputStream().use { out ->
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                    out.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
        val file = temporary.newFile("sample.png").apply { writeBytes(pngBytes) }
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val result =
            requireNotNull(
                MediaPipeline.readDownscaledJpeg(resolver, Uri.fromFile(file), maxEdgePx = 2048, quality = 85),
            )
        assertEquals(ImageContainerKind.Jpeg, imageContainerKind(result.bytes))
    }

    private fun encodeTestJpeg(
        width: Int,
        height: Int,
        quality: Int,
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint()
        for (y in 0 until height step 8) {
            for (x in 0 until width step 8) {
                paint.color = Color.rgb((x * 13 + y * 7) and 0xff, (x * 5 + y * 17) and 0xff, (x * 19 + y * 3) and 0xff)
                canvas.drawRect(x.toFloat(), y.toFloat(), (x + 8).toFloat(), (y + 8).toFloat(), paint)
            }
        }
        return try {
            ByteArrayOutputStream().use { out ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out))
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun encodeReencodedControl(
        source: ByteArray,
        quality: Int,
    ): ByteArray {
        val decoded = requireNotNull(MediaPipeline.decodeSampledBitmap(source, 2048, honorExifOrientation = true))
        return try {
            ByteArrayOutputStream().use { out ->
                assertTrue(decoded.compress(Bitmap.CompressFormat.JPEG, quality, out))
                out.toByteArray()
            }
        } finally {
            decoded.recycle()
        }
    }

    private fun injectComSegment(
        jpeg: ByteArray,
        comment: String,
    ): ByteArray {
        val payload = comment.toByteArray(StandardCharsets.UTF_8)
        val length = payload.size + 2
        val out = ByteArrayOutputStream(jpeg.size + payload.size + 4)
        out.write(jpeg, 0, 2) // SOI
        out.write(0xff)
        out.write(0xfe) // COM marker
        out.write((length ushr 8) and 0xff)
        out.write(length and 0xff)
        out.write(payload)
        out.write(jpeg, 2, jpeg.size - 2)
        return out.toByteArray()
    }

    private fun injectExifOrientation(
        jpeg: ByteArray,
        orientation: Int,
    ): ByteArray {
        // Minimal little-endian TIFF EXIF APP1 block with one IFD0 Orientation tag (0x0112).
        val tiff =
            byteArrayOf(
                'I'.code.toByte(),
                'I'.code.toByte(),
                42,
                0,
                8,
                0,
                0,
                0,
                1,
                0,
                0x12,
                0x01,
                3,
                0,
                1,
                0,
                0,
                0,
                orientation.toByte(),
                0,
                0,
                0,
                0,
                0,
                0,
                0,
            )
        val header = byteArrayOf('E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0)
        val length = 2 + header.size + tiff.size
        val out = ByteArrayOutputStream(jpeg.size + length + 2)
        out.write(jpeg, 0, 2)
        out.write(0xff)
        out.write(0xe1)
        out.write((length ushr 8) and 0xff)
        out.write(length and 0xff)
        out.write(header)
        out.write(tiff)
        out.write(jpeg, 2, jpeg.size - 2)
        return out.toByteArray()
    }
}
