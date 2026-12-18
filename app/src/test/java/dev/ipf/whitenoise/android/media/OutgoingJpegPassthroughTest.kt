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
import java.awt.color.ColorSpace
import java.awt.color.ICC_Profile
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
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
            val gpsCanary = "GPS-LAT-37.7749-CANARY"
            val xmpCanary = "XMP-CAMERA-SERIAL-998877"
            val comCanary = "COM-PRIVATE-NOTE-42"
            val sourceWithMetadata =
                injectComSegment(
                    injectXmpApp1(
                        injectExifOrientationAndGpsCanary(baseCompact, orientation = 1, gpsCanary = gpsCanary),
                        xmpCanary,
                    ),
                    comCanary,
                )
            val strippedExpected = requireNotNull(stripJpegMetadata(sourceWithMetadata))
            assertTrue(
                "stripped fixture markers=${describeJpegMarkers(strippedExpected)}",
                hasOnlySafePassthroughJpegSegments(strippedExpected),
            )

            val directReencoded = encodeReencodedControl(sourceWithMetadata, quality = 92)
            assertTrue(
                "test fixture must bloat on Q92 re-encode (${strippedExpected.size} vs ${directReencoded.size})",
                strippedExpected.size < directReencoded.size,
            )

            // Local content URI path uses single-read passthrough and strips APP1 EXIF/GPS, APP1 XMP, and COM.
            val file = temporary.newFile("compact-local.jpg").apply { writeBytes(sourceWithMetadata) }
            val resolver = RuntimeEnvironment.getApplication().contentResolver
            val uriResult =
                requireNotNull(
                    MediaPipeline.readDownscaledJpeg(resolver, Uri.fromFile(file), maxEdgePx = 2048, quality = 92),
                )
            assertArrayEquals(strippedExpected, uriResult.bytes)
            val uriLatin = uriResult.bytes.toString(StandardCharsets.ISO_8859_1)
            assertFalse("EXIF GPS canary must be stripped", uriLatin.contains(gpsCanary))
            assertFalse("XMP canary must be stripped", uriLatin.contains(xmpCanary))
            assertFalse("COM canary must be stripped", uriLatin.contains(comCanary))

            // PhotoEditorRenderer unedited path avoids Q85/Q92 bloat on local photo picks and strips all canaries.
            val renderer = PhotoEditorRenderer(renderDispatcher = UnconfinedTestDispatcher())
            val rendered = renderer.render(sourceWithMetadata, PhotoEditRecipe.Original, MediaQuality.High)
            assertTrue(rendered is PhotoEditorRenderResult.Success)
            val image = (rendered as PhotoEditorRenderResult.Success).image
            assertArrayEquals(strippedExpected, image.bytes)
            assertEquals("image/jpeg", image.mediaType)
            val editorLatin = image.bytes.toString(StandardCharsets.ISO_8859_1)
            assertFalse(editorLatin.contains(gpsCanary))
            assertFalse(editorLatin.contains(xmpCanary))
            assertFalse(editorLatin.contains(comCanary))

            // Remote byte-array path (web image search) always re-encodes pixels rather than passing through.
            val remoteReencoded =
                requireNotNull(
                    MediaPipeline.readDownscaledJpeg(sourceWithMetadata, maxEdgePx = 2048, quality = 92),
                )
            assertFalse(remoteReencoded.bytes.contentEquals(strippedExpected))
            assertTrue(remoteReencoded.bytes.size > strippedExpected.size)
        }

    /** Verifies APP0 thumbnails are dropped on strip and ICC profiles fail closed to re-encoding without leaks. */
    @Test
    fun app0ThumbnailsAndIccProfilesFailClosedToReencodeWithoutLeakingCanaries() =
        runTest {
            val baseCompact = encodeTestJpeg(width = 320, height = 240, quality = 45)
            val cases =
                listOf(
                    Triple("jfif-thumb", injectJfifThumbnailApp0(baseCompact, "JFIF-THUMB-LEAK"), "JFIF-THUMB-LEAK"),
                    Triple("jfxx-thumb", injectJfxxApp0(baseCompact, "JFXX-THUMB-LEAK"), "JFXX-THUMB-LEAK"),
                    Triple("icc-profile", injectIccApp2(baseCompact, "ICC-MAKER-MODEL-LEAK"), "ICC-MAKER-MODEL-LEAK"),
                )
            val resolver = RuntimeEnvironment.getApplication().contentResolver
            val renderer = PhotoEditorRenderer(renderDispatcher = UnconfinedTestDispatcher())
            cases.forEach { (name, source, canary) ->
                assertFalse(
                    "$name raw source must fail passthrough allowlist",
                    hasOnlySafePassthroughJpegSegments(source),
                )
                val stripped = requireNotNull(stripJpegMetadata(source))
                if (name == "icc-profile") {
                    assertFalse("$name must fail passthrough allowlist", hasOnlySafePassthroughJpegSegments(stripped))
                } else {
                    assertFalse(
                        "$name strip must drop canary",
                        stripped.toString(StandardCharsets.ISO_8859_1).contains(canary),
                    )
                }
                val file = temporary.newFile("$name.jpg").apply { writeBytes(source) }
                val uriResult =
                    requireNotNull(
                        MediaPipeline.readDownscaledJpeg(resolver, Uri.fromFile(file), maxEdgePx = 2048, quality = 85),
                    )
                val rendered = renderer.render(source, PhotoEditRecipe.Original, MediaQuality.Standard)
                val editorBytes = (rendered as PhotoEditorRenderResult.Success).image.bytes
                if (name == "icc-profile") {
                    assertFalse("$name URI path must re-encode", uriResult.bytes.contentEquals(stripped))
                    assertFalse("$name editor path must re-encode", editorBytes.contentEquals(stripped))
                }
                assertFalse("$name URI leak", uriResult.bytes.toString(StandardCharsets.ISO_8859_1).contains(canary))
                assertFalse("$name editor leak", editorBytes.toString(StandardCharsets.ISO_8859_1).contains(canary))
            }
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
                // Android 14+/Skia attaches a default sRGB APP2 ICC profile; strip APP2 so the base
                // fixture models a standard ICC-free JFIF JPEG (ICC rejection is tested separately).
                stripApp2Segments(out.toByteArray())
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun stripApp2Segments(jpeg: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(jpeg.size)
        out.write(jpeg, 0, 2)
        var pos = 2
        var finished = false
        while (!finished && pos < jpeg.size && (jpeg[pos].toInt() and 0xff) == 0xff) {
            val markerStart = pos
            while (pos < jpeg.size && (jpeg[pos].toInt() and 0xff) == 0xff) pos++
            if (pos >= jpeg.size) {
                finished = true
            } else {
                val marker = jpeg[pos++].toInt() and 0xff
                if (marker == 0xd9 || marker == 0xda) {
                    out.write(jpeg, markerStart, jpeg.size - markerStart)
                    finished = true
                } else {
                    val length = ((jpeg[pos].toInt() and 0xff) shl 8) or (jpeg[pos + 1].toInt() and 0xff)
                    val end = pos + length
                    if (marker != 0xe2) out.write(jpeg, markerStart, end - markerStart)
                    pos = end
                }
            }
        }
        return out.toByteArray()
    }

    private fun describeJpegMarkers(jpeg: ByteArray): List<String> {
        val markers = mutableListOf<String>()
        var pos = 2
        var finished = false
        while (!finished && pos + 1 < jpeg.size && (jpeg[pos].toInt() and 0xff) == 0xff) {
            while (pos < jpeg.size && (jpeg[pos].toInt() and 0xff) == 0xff) pos++
            if (pos >= jpeg.size) {
                finished = true
            } else {
                val marker = jpeg[pos++].toInt() and 0xff
                markers += "0x%02x".format(marker)
                if (marker == 0xd9 || marker == 0xda || pos + 2 > jpeg.size) {
                    finished = true
                } else {
                    val length = ((jpeg[pos].toInt() and 0xff) shl 8) or (jpeg[pos + 1].toInt() and 0xff)
                    pos += length
                }
            }
        }
        return markers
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
    ): ByteArray = injectExifOrientationAndGpsCanary(jpeg, orientation, gpsCanary = "")

    private fun injectExifOrientationAndGpsCanary(
        jpeg: ByteArray,
        orientation: Int,
        gpsCanary: String,
    ): ByteArray {
        val tiffBase =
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
        val canaryBytes = gpsCanary.toByteArray(StandardCharsets.UTF_8)
        val header = byteArrayOf('E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0)
        return injectSegment(jpeg, marker = 0xe1, payload = header + tiffBase + canaryBytes)
    }

    private fun injectXmpApp1(
        jpeg: ByteArray,
        canary: String,
    ): ByteArray {
        val xmp = "http://ns.adobe.com/xap/1.0/\u0000<x:xmpmeta>$canary</x:xmpmeta>".toByteArray(StandardCharsets.UTF_8)
        return injectSegment(jpeg, marker = 0xe1, payload = xmp)
    }

    private fun injectJfifThumbnailApp0(
        jpeg: ByteArray,
        canary: String,
    ): ByteArray {
        // JFIF header with non-zero thumbnail dimensions (2x2 = 12 bytes) plus canary bytes.
        val header = "JFIF\u0000".toByteArray(StandardCharsets.US_ASCII)
        val fields = byteArrayOf(1, 1, 0, 0, 1, 0, 1, 2, 2)
        val payload = header + fields + canary.toByteArray(StandardCharsets.UTF_8)
        return injectSegment(jpeg, marker = 0xe0, payload = payload)
    }

    private fun injectJfxxApp0(
        jpeg: ByteArray,
        canary: String,
    ): ByteArray {
        val payload =
            byteArrayOf('J'.code.toByte(), 'F'.code.toByte(), 'X'.code.toByte(), 'X'.code.toByte(), 0, 0x10) +
                canary.toByteArray(StandardCharsets.UTF_8)
        return injectSegment(jpeg, marker = 0xe0, payload = payload)
    }

    private fun injectIccApp2(
        jpeg: ByteArray,
        canary: String,
    ): ByteArray {
        val profile = ICC_Profile.getInstance(ICC_Profile.getInstance(ColorSpace.CS_sRGB).data)
        val ascii = "$canary\u0000".toByteArray(StandardCharsets.US_ASCII)
        val desc =
            ByteBuffer
                .allocate(12 + ascii.size + 78)
                .put("desc".toByteArray(StandardCharsets.US_ASCII))
                .putInt(0)
                .putInt(ascii.size)
                .put(ascii)
                .array()
        profile.setData(ICC_Profile.icSigProfileDescriptionTag, desc)
        val payload = "ICC_PROFILE\u0000\u0001\u0001".toByteArray(StandardCharsets.US_ASCII) + profile.data
        return injectSegment(jpeg, marker = 0xe2, payload = payload)
    }

    private fun injectSegment(
        jpeg: ByteArray,
        marker: Int,
        payload: ByteArray,
    ): ByteArray {
        val length = 2 + payload.size
        val out = ByteArrayOutputStream(jpeg.size + length + 2)
        out.write(jpeg, 0, 2)
        out.write(0xff)
        out.write(marker)
        out.write((length ushr 8) and 0xff)
        out.write(length and 0xff)
        out.write(payload)
        out.write(jpeg, 2, jpeg.size - 2)
        return out.toByteArray()
    }
}
