package dev.ipf.whitenoise.android.media

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MediaPipelineSniffImageMediaTypeResolverTest {
    @After
    fun tearDown() {
        ShadowContentResolver.reset()
    }

    @Test
    fun sniffImageMediaType_swallowsDeadProviderOpenInputStreamExceptions() {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://$AUTHORITY/ghost.jpg")
        ShadowContentResolver.registerProviderInternal(AUTHORITY, GhostProvider())
        val shadowResolver = shadowOf(context.contentResolver)
        shadowResolver.registerInputStreamSupplier(uri) {
            throw IllegalArgumentException("Unknown URI")
        }

        assertNull(MediaPipeline.sniffImageMediaType(context.contentResolver, uri))
    }

    @Test
    fun sniffImageMediaType_swallowsNullPointerFromOpenInputStream() {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://$AUTHORITY/released.jpg")
        ShadowContentResolver.registerProviderInternal(AUTHORITY, GhostProvider())
        val shadowResolver = shadowOf(context.contentResolver)
        shadowResolver.registerInputStreamSupplier(uri) {
            throw NullPointerException("provider released")
        }

        assertNull(MediaPipeline.sniffImageMediaType(context.contentResolver, uri))
    }

    @Test
    fun sniffImageMediaType_readsBoundedJpegHeaderFromResolver() {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://$AUTHORITY/photo.jpg")
        ShadowContentResolver.registerProviderInternal(AUTHORITY, GhostProvider())
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) {
            ByteArrayInputStream(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()))
        }

        assertEquals("image/jpeg", MediaPipeline.sniffImageMediaType(context.contentResolver, uri))
    }

    @Test
    fun animationProbeFailureFailsClosedForTheSendPath() {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://$AUTHORITY/broken.png")
        ShadowContentResolver.registerProviderInternal(AUTHORITY, GhostProvider())
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) {
            object : InputStream() {
                override fun read(): Int = throw UnsupportedOperationException("provider stream failed")
            }
        }

        assertEquals(
            ImageAnimationStatus.INDETERMINATE,
            MediaPipeline.imageAnimationStatus(context.contentResolver, uri),
        )
        assertTrue(MediaPipeline.shouldPreserveOriginalImageSource(context.contentResolver, uri))
    }

    @Test
    fun animatedWebpWithLargeIccChunkIsDetectedFromTheVp8xFlag() {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://$AUTHORITY/animated.webp")
        val body =
            webpChunk("VP8X", byteArrayOf(0x02) + ByteArray(9)) +
                webpChunk("ICCP", ByteArray(5_000)) +
                webpChunk("ANIM", ByteArray(6))
        val webp = "RIFF".encodeToByteArray() + u32le(body.size + 4) + "WEBP".encodeToByteArray() + body
        ShadowContentResolver.registerProviderInternal(AUTHORITY, GhostProvider())
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(webp) }

        assertEquals(
            ImageAnimationStatus.ANIMATED,
            MediaPipeline.imageAnimationStatus(context.contentResolver, uri),
        )
    }

    @Test
    fun apngAndStaticPngAreDistinguishedBeforePixelData() {
        val context = RuntimeEnvironment.getApplication()
        val animatedUri = Uri.parse("content://$AUTHORITY/animated.png")
        val staticUri = Uri.parse("content://$AUTHORITY/static.png")
        val prefix = PNG_SIGNATURE + pngChunk("IHDR", ByteArray(13))
        ShadowContentResolver.registerProviderInternal(AUTHORITY, GhostProvider())
        shadowOf(context.contentResolver).registerInputStreamSupplier(animatedUri) {
            ByteArrayInputStream(prefix + pngChunk("acTL", ByteArray(8)) + pngChunk("IDAT", byteArrayOf(1)))
        }
        shadowOf(context.contentResolver).registerInputStreamSupplier(staticUri) {
            ByteArrayInputStream(prefix + pngChunk("IDAT", ByteArray(5_000)))
        }

        assertEquals(
            ImageAnimationStatus.ANIMATED,
            MediaPipeline.imageAnimationStatus(context.contentResolver, animatedUri),
        )
        assertEquals(
            ImageAnimationStatus.STATIC,
            MediaPipeline.imageAnimationStatus(context.contentResolver, staticUri),
        )
    }

    @Test
    fun pngPrefixWithoutAnimationControlOrImageDataIsIndeterminate() {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://$AUTHORITY/truncated.png")
        val png = PNG_SIGNATURE + pngChunk("iCCP", ByteArray(5_000))
        ShadowContentResolver.registerProviderInternal(AUTHORITY, GhostProvider())
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(png) }

        assertEquals(
            ImageAnimationStatus.INDETERMINATE,
            MediaPipeline.imageAnimationStatus(context.contentResolver, uri),
        )
    }

    /** A long color profile, text or provenance chunk must not hide that the picture is a still one. */
    @Test
    fun stillPngWithLongChunksBeforeItsPixelsIsStatic() {
        val starts =
            listOf(
                pngChunk("iCCP", ByteArray(5_000)),
                pngChunk("iTXt", ByteArray(300_000)),
                pngChunk("sRGB", ByteArray(1)) + pngChunk("iCCP", ByteArray(3_000)) +
                    pngChunk("eXIf", ByteArray(9_000)),
            )
        starts.forEach { start ->
            val png = PNG_START + start + pngChunk("IDAT", ByteArray(20_000))
            assertEquals(ImageAnimationStatus.STATIC, animationStatusOf { ByteArrayInputStream(png) })
        }
    }

    /** The first pixel or animation chunk is found wherever it falls around the end of the short prefix. */
    @Test
    fun pngChunksAroundTheEndOfThePrefixAreFollowed() {
        val chunkOverhead = 12
        for (nextChunkOffset in PREFIX_BYTES - 9..PREFIX_BYTES + 9) {
            val filler = ByteArray(nextChunkOffset - PNG_START.size - chunkOverhead)
            val start = PNG_START + pngChunk("iCCP", filler)
            val still = start + pngChunk("IDAT", ByteArray(100))
            val animated = start + pngChunk("acTL", ByteArray(8)) + pngChunk("IDAT", ByteArray(100))
            assertEquals(
                "still image data at $nextChunkOffset",
                ImageAnimationStatus.STATIC,
                animationStatusOf { ByteArrayInputStream(still) },
            )
            assertEquals(
                "animation control at $nextChunkOffset",
                ImageAnimationStatus.ANIMATED,
                animationStatusOf { ByteArrayInputStream(animated) },
            )
        }
    }

    /** Reading on must find the animation control chunk, so an animated PNG is never flattened. */
    @Test
    fun animatedPngWithALongColorProfileStaysAnimated() {
        val png =
            PNG_START + pngChunk("iCCP", ByteArray(5_000)) + pngChunk("acTL", ByteArray(8)) +
                pngChunk("IDAT", ByteArray(100))

        assertEquals(ImageAnimationStatus.ANIMATED, animationStatusOf { ByteArrayInputStream(png) })
    }

    /** Providers may hand out a single byte per read; chunk positions must not drift. */
    @Test
    fun pngFromAProviderWithShortReadsIsFollowed() {
        val png = PNG_START + pngChunk("iCCP", ByteArray(5_000)) + pngChunk("IDAT", ByteArray(100))
        val oneByteReads = {
            object : ByteArrayInputStream(png) {
                override fun read(
                    target: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int = super.read(target, offset, minOf(length, 1))
            }
        }

        assertEquals(ImageAnimationStatus.STATIC, animationStatusOf(oneByteReads))
    }

    /** A chunk that claims more than the file holds leaves the answer open, whatever follows inside it. */
    @Test
    fun pngWithAFalseOrCutOffChunkLengthStaysIndeterminate() {
        val hugeLength = ByteBuffer.allocate(Int.SIZE_BYTES).putInt(-1).array()
        val falseLength =
            PNG_START + hugeLength + "iCCP".toByteArray(Charsets.US_ASCII) + ByteArray(5_000) +
                pngChunk("IDAT", ByteArray(100))
        val cutOff = (PNG_START + pngChunk("iCCP", ByteArray(50_000))).copyOf(20_000)

        listOf(falseLength, cutOff).forEach { png ->
            assertEquals(ImageAnimationStatus.INDETERMINATE, animationStatusOf { ByteArrayInputStream(png) })
        }
    }

    /** A file made of chunks without end is given up on at a fixed point instead of being read forever. */
    @Test
    fun endlessPngChunksAreGivenUpOnAtAFixedPoint() {
        val chunk = pngChunk("tEXt", ByteArray(60_000))
        var served = 0L
        val endless =
            object : InputStream() {
                override fun read(): Int {
                    val offset = served++
                    // The check catches exceptions, so only an error makes a missing limit fail here and not hang.
                    if (offset > READ_LIMIT_BYTES) throw AssertionError("read past the limit")
                    return if (offset < PNG_START.size) {
                        PNG_START[offset.toInt()].toInt() and 0xff
                    } else {
                        chunk[((offset - PNG_START.size) % chunk.size).toInt()].toInt() and 0xff
                    }
                }
            }

        assertEquals(ImageAnimationStatus.INDETERMINATE, animationStatusOf { endless })
        assertTrue("read $served bytes", served <= READ_LIMIT_BYTES)
    }

    /** Classifies the stream that [open] returns through the same provider entry the send path uses. */
    private fun animationStatusOf(open: () -> InputStream): ImageAnimationStatus {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://$AUTHORITY/picked.png")
        ShadowContentResolver.registerProviderInternal(AUTHORITY, GhostProvider())
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) { open() }
        return MediaPipeline.imageAnimationStatus(context.contentResolver, uri)
    }

    @Test
    fun staticAndAnimatedIsoBmffBrandsAreDistinguished() {
        val context = RuntimeEnvironment.getApplication()
        val staticAvif = Uri.parse("content://$AUTHORITY/static.avif")
        val animatedAvif = Uri.parse("content://$AUTHORITY/animated.avif")
        val staticHeic = Uri.parse("content://$AUTHORITY/static.heic")
        ShadowContentResolver.registerProviderInternal(AUTHORITY, GhostProvider())
        shadowOf(context.contentResolver).registerInputStreamSupplier(staticAvif) {
            ByteArrayInputStream(isoBmffFileTypeBox("avif", "mif1"))
        }
        shadowOf(context.contentResolver).registerInputStreamSupplier(animatedAvif) {
            ByteArrayInputStream(isoBmffFileTypeBox("avis", "avif"))
        }
        shadowOf(context.contentResolver).registerInputStreamSupplier(staticHeic) {
            ByteArrayInputStream(isoBmffFileTypeBox("heic", "mif1"))
        }

        assertEquals(
            ImageAnimationStatus.STATIC,
            MediaPipeline.imageAnimationStatus(context.contentResolver, staticAvif),
        )
        assertEquals(
            ImageAnimationStatus.ANIMATED,
            MediaPipeline.imageAnimationStatus(context.contentResolver, animatedAvif),
        )
        assertEquals(
            ImageAnimationStatus.STATIC,
            MediaPipeline.imageAnimationStatus(context.contentResolver, staticHeic),
        )
    }

    private fun webpChunk(
        fourCc: String,
        payload: ByteArray,
    ): ByteArray =
        fourCc.encodeToByteArray() +
            u32le(payload.size) +
            payload +
            if (payload.size % 2 == 1) byteArrayOf(0) else byteArrayOf()

    private fun u32le(value: Int): ByteArray =
        byteArrayOf(
            (value and 0xff).toByte(),
            ((value ushr 8) and 0xff).toByte(),
            ((value ushr 16) and 0xff).toByte(),
            ((value ushr 24) and 0xff).toByte(),
        )

    private fun pngChunk(
        type: String,
        data: ByteArray,
    ): ByteArray =
        ByteArrayOutputStream().use { output ->
            output.write(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(data.size).array())
            output.write(type.toByteArray(Charsets.US_ASCII))
            output.write(data)
            output.write(ByteArray(Int.SIZE_BYTES))
            output.toByteArray()
        }

    private fun isoBmffFileTypeBox(
        majorBrand: String,
        vararg compatibleBrands: String,
    ): ByteArray {
        val size = 16 + compatibleBrands.size * 4
        return ByteBuffer
            .allocate(size)
            .putInt(size)
            .put("ftyp".toByteArray(Charsets.US_ASCII))
            .put(majorBrand.toByteArray(Charsets.US_ASCII))
            .putInt(0)
            .apply {
                compatibleBrands.forEach { brand -> put(brand.toByteArray(Charsets.US_ASCII)) }
            }.array()
    }

    private class GhostProvider : ContentProvider() {
        override fun onCreate(): Boolean = true

        override fun getType(uri: Uri): String? = null

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        override fun insert(
            uri: Uri,
            values: ContentValues?,
        ): Uri? = null

        override fun delete(
            uri: Uri,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0
    }

    private companion object {
        const val AUTHORITY = "dev.ipf.whitenoise.android.media.sniff-image-test"
        val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)

        /** The signature and an empty 13-byte header chunk, with its length, type and checksum. */
        val PNG_START = PNG_SIGNATURE + byteArrayOf(0, 0, 0, 13) + "IHDR".toByteArray(Charsets.US_ASCII) + ByteArray(17)

        /** Where the short prefix used for the other formats ends. */
        const val PREFIX_BYTES = 4096

        /** The 8 MiB chunk limit plus room for one read-ahead buffer. */
        const val READ_LIMIT_BYTES = 8L * 1024 * 1024 + 64 * 1024
    }
}
