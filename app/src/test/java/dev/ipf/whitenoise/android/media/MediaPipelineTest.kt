package dev.ipf.whitenoise.android.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.color.ColorSpace
import java.awt.color.ICC_Profile
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

class MediaPipelineTest {
    /** Target dimensions shrink the long edge into the box, keep the aspect and report 0x0 for a failed decode. */
    @Test
    fun targetDimensions_scalesLongEdgeIntoTheBoxPreservingAspect() {
        listOf(
            Triple(800, 600, 1920) to (800 to 600),
            Triple(1920, 1920, 1920) to (1920 to 1920),
            Triple(4000, 3000, 1920) to (1920 to 1440),
            Triple(3024, 4032, 1920) to (1440 to 1920),
            // The short edge is coerced to at least one pixel.
            Triple(19200, 10, 1920) to (1920 to 1),
            // (0, 0) is the decode-failure sentinel.
            Triple(0, 100, 1920) to (0 to 0),
            Triple(100, 0, 1920) to (0 to 0),
            Triple(-1, 100, 1920) to (0 to 0),
            Triple(100, 100, 0) to (0 to 0),
        ).forEach { (input, expected) ->
            val (w, h, max) = input
            assertEquals("$input", expected, MediaPipeline.targetDimensions(w, h, maxEdgePx = max))
        }
    }

    /** The sample size is the largest power of two that keeps the decode at least as large as the target. */
    @Test
    fun inSampleSize_isThePowerOfTwoThatKeepsTheDecodeAtLeastTheTarget() {
        listOf(
            listOf(800, 600, 1000, 1000) to 1,
            listOf(800, 600, 800, 600) to 1,
            listOf(4000, 3000, 1920, 1440) to 2,
            listOf(8000, 6000, 1920, 1440) to 4,
            // A non-positive target must not loop forever.
            listOf(1000, 1000, 0, 0) to 1,
        ).forEach { (input, expected) ->
            assertEquals("$input", expected, MediaPipeline.computeInSampleSize(input[0], input[1], input[2], input[3]))
        }
    }

    /** Converting to JPEG swaps only the final real extension and gives blank names a default. */
    @Test
    fun swapExtensionToJpg_replacesOnlyTheLastRealExtension() {
        mapOf(
            "photo.png" to "photo.jpg",
            "img.HEIC" to "img.jpg",
            "scan.webp" to "scan.jpg",
            "photo" to "photo.jpg",
            // Overwriting a leading-dot name would produce a hidden ".jpg".
            ".env" to ".env.jpg",
            "my.photo.from.2026.png" to "my.photo.from.2026.jpg",
            "" to "image.jpg",
            "   " to "image.jpg",
        ).forEach { (input, expected) -> assertEquals(input, expected, MediaPipeline.swapExtensionToJpg(input)) }
    }

    /** Remote filenames lose any path components and fall back to a default name when nothing usable remains. */
    @Test
    fun safeDisplayName_hardensRemoteSuppliedFilenames() {
        mapOf(
            "photo.jpg" to "photo.jpg",
            // A malicious imeta filename must not escape the target directory.
            "../../../databases/evil.jpg" to "evil.jpg",
            "..\\..\\x.jpg" to "x.jpg",
            "a/b\\c/x.jpg" to "x.jpg",
            "" to "image.jpg",
            "   " to "image.jpg",
            "." to "image.jpg",
            ".." to "image.jpg",
            "foo/.." to "image.jpg",
            "pho\u0000to.jpg" to "photo.jpg",
            "\u0000\u001F\u007F" to "image.jpg",
            // Right-to-left override would display "invoice\u202Efdp.apk" as "invoicekpa.pdf".
            "invoice\u202Efdp.apk" to "invoicefdp.apk",
            "\u2066report\u2069.pdf" to "report.pdf",
            "a\u200Bb\uFEFF.txt" to "ab.txt",
            "\u200B.\u200B." to "image.jpg",
        ).forEach { (input, expected) -> assertEquals(input, expected, MediaPipeline.safeDisplayName(input)) }
        assertEquals("file", MediaPipeline.safeDisplayName("\u202E\u2066", "file"))
        val sanitized = MediaPipeline.safeDisplayName("a".repeat(240) + ".jpeg")
        assertEquals(120, sanitized.length)
        assertEquals(".jpeg", sanitized.takeLast(5))
    }

    @Test
    fun jpegExifOrientation_readsBigEndianOrientationTag() {
        val jpeg = minimalJpegWith(exifOrientationSegment(MediaPipeline.EXIF_ORIENTATION_ROTATE_90))
        assertEquals(MediaPipeline.EXIF_ORIENTATION_ROTATE_90, MediaPipeline.jpegExifOrientation(jpeg))
    }

    @Test
    fun jpegExifOrientation_readsLittleEndianOrientationTag() {
        val jpeg = minimalJpegWith(exifOrientationSegment(MediaPipeline.EXIF_ORIENTATION_ROTATE_270, littleEndian = true))
        assertEquals(MediaPipeline.EXIF_ORIENTATION_ROTATE_270, MediaPipeline.jpegExifOrientation(jpeg))
    }

    @Test
    fun jpegExifOrientation_readsOrientationFromHeaderPrefix() {
        // ContentResolver fallback reads only the bounded header prefix after
        // ExifInterface throws. The hand parser must return as soon as it has
        // the APP1 orientation tag instead of requiring the later scan bytes.
        val prefixOnly =
            byteArrayOf(0xff.toByte(), 0xd8.toByte()) +
                exifOrientationSegment(MediaPipeline.EXIF_ORIENTATION_ROTATE_90)
        assertEquals(MediaPipeline.EXIF_ORIENTATION_ROTATE_90, MediaPipeline.jpegExifOrientation(prefixOnly))
    }

    @Test
    fun targetDimensionsForExifOrientation_usesDisplayOrientationForRotatedSources() {
        // Android camera captures often store a landscape sensor buffer plus
        // EXIF Orientation=Rotate90. The display/downscale box must treat that
        // as a portrait source or the encoded dimensions and thumbhash drift.
        assertEquals(
            1440 to 1920,
            MediaPipeline.targetDimensionsForExifOrientation(
                srcWidth = 4032,
                srcHeight = 3024,
                maxEdgePx = 1920,
                orientation = MediaPipeline.EXIF_ORIENTATION_ROTATE_90,
            ),
        )
    }

    @Test
    fun exifOrientationRequiresPixelTransform_flagsRotationsAndMirrors() {
        assertFalse(MediaPipeline.exifOrientationRequiresPixelTransform(MediaPipeline.EXIF_ORIENTATION_NORMAL))
        assertTrue(MediaPipeline.exifOrientationRequiresPixelTransform(MediaPipeline.EXIF_ORIENTATION_ROTATE_90))
        assertTrue(MediaPipeline.exifOrientationRequiresPixelTransform(MediaPipeline.EXIF_ORIENTATION_FLIP_HORIZONTAL))
    }

    @Test
    fun originalJpegStrip_dropsMetadataSegmentsButKeepsScanBytes() {
        val scan = byteArrayOf(0x11, 0x22, 0xff.toByte(), 0x00, 0x33, 0xff.toByte(), 0xd9.toByte())
        val standardJfif = "JFIF\u0000".encodeToByteArray() + byteArrayOf(1, 1, 0, 0, 1, 0, 1, 0, 0)
        val jpeg =
            byteArrayOf(0xff.toByte(), 0xd8.toByte()) +
                jpegSegment(0xe0, standardJfif) +
                jpegSegment(0xe1, "Exif\u0000\u0000gps".encodeToByteArray()) +
                jpegSegment(0xfe, "camera comment".encodeToByteArray()) +
                jpegSegment(0xdb, byteArrayOf(1, 2, 3)) +
                jpegSegment(0xda, byteArrayOf(0, 1, 2, 3)) +
                scan
        val stripped = MediaPipeline.stripOriginalImageMetadata(jpeg)!!
        assertTrue(stripped.startsWithSubsequence(byteArrayOf(0xff.toByte(), 0xd8.toByte())))
        assertFalse(stripped.containsAscii("Exif"))
        assertFalse(stripped.containsAscii("camera comment"))
        assertTrue(stripped.containsAscii("JFIF"))
        assertTrue(stripped.endsWithSubsequence(scan))
    }

    @Test
    fun originalJpegStripDropsUntrustedAppSegmentsWhileKeepingJfifIccAndAdobeColorTransform() {
        val scan = byteArrayOf(0x11, 0x22, 0xff.toByte(), 0xd9.toByte())
        val validIccPayload =
            "ICC_PROFILE\u0000\u0001\u0001".encodeToByteArray() + ICC_Profile.getInstance(ColorSpace.CS_sRGB).data
        val validAdobePayload = "Adobe".encodeToByteArray() + byteArrayOf(0, 100, 0, 0, 0, 0, 2)
        val bogusAdobePayload = "Adobe-secret-metadata".encodeToByteArray()
        val standardJfif = "JFIF\u0000".encodeToByteArray() + byteArrayOf(1, 1, 0, 0, 1, 0, 1, 0, 0)
        val jpeg =
            byteArrayOf(0xff.toByte(), 0xd8.toByte()) +
                jpegSegment(0xe0, standardJfif) +
                jpegSegment(0xe1, "Exif\u0000\u0000app1-gps".encodeToByteArray()) +
                jpegSegment(0xe2, validIccPayload) +
                jpegSegment(0xe2, "MPF\u0000app2-mpf".encodeToByteArray()) +
                jpegSegment(0xe3, "META\u0000app3-meta".encodeToByteArray()) +
                jpegSegment(0xe4, "app4-vendor".encodeToByteArray()) +
                jpegSegment(0xe5, "app5-vendor".encodeToByteArray()) +
                jpegSegment(0xe6, "app6-vendor".encodeToByteArray()) +
                jpegSegment(0xe7, "app7-vendor".encodeToByteArray()) +
                jpegSegment(0xe8, "app8-vendor".encodeToByteArray()) +
                jpegSegment(0xe9, "app9-vendor".encodeToByteArray()) +
                jpegSegment(0xea, "app10-vendor".encodeToByteArray()) +
                jpegSegment(0xeb, "JP\u0000app11-jumbf-c2pa".encodeToByteArray()) +
                jpegSegment(0xec, "Ducky\u0000app12-ducky".encodeToByteArray()) +
                jpegSegment(0xed, "Photoshop 3.0\u0000app13-iptc".encodeToByteArray()) +
                jpegSegment(0xee, validAdobePayload) +
                jpegSegment(0xee, bogusAdobePayload) +
                jpegSegment(0xef, "app15-vendor".encodeToByteArray()) +
                jpegSegment(0xfe, "comment-secret".encodeToByteArray()) +
                jpegSegment(0xdb, byteArrayOf(1, 2, 3)) +
                jpegSegment(0xda, byteArrayOf(0, 1, 2, 3)) +
                scan
        val stripped = MediaPipeline.stripOriginalImageMetadata(jpeg)!!
        assertTrue(stripped.containsAscii("JFIF"))
        assertTrue(stripped.containsSubsequence(validIccPayload))
        assertTrue(stripped.containsSubsequence(validAdobePayload))
        listOf(
            "app1-gps",
            "app2-mpf",
            "app3-meta",
            "app4-vendor",
            "app5-vendor",
            "app6-vendor",
            "app7-vendor",
            "app8-vendor",
            "app9-vendor",
            "app10-vendor",
            "app11-jumbf-c2pa",
            "app12-ducky",
            "app13-iptc",
            "Adobe-secret-metadata",
            "app15-vendor",
            "comment-secret",
        ).forEach { forbidden ->
            assertFalse("expected $forbidden to be stripped", stripped.containsAscii(forbidden))
        }
        assertTrue(stripped.contentEquals(MediaPipeline.stripOriginalImageMetadata(stripped)))
        assertTrue(stripped.endsWithSubsequence(scan))
    }

    @Test
    fun recompressedJpegDisplayNameSanitizesProviderTraversalBidiAndControlCharacters() {
        assertEquals(
            "secretphoto.jpg",
            OutgoingMediaNames.safeRecompressedJpegFileName("../../\u202Esecret\n\u0007photo.png"),
        )
        assertEquals(
            "image.jpg",
            OutgoingMediaNames.safeRecompressedJpegFileName("../../.."),
        )
        assertEquals(
            "image.jpg",
            OutgoingMediaNames.safeRecompressedJpegFileName(null),
        )
        val oversized = OutgoingMediaNames.safeRecompressedJpegFileName("a".repeat(250))
        assertTrue(oversized.endsWith(".jpg"))
        assertTrue(oversized.length <= 128)
    }

    @Test
    fun originalGifStripDropsCommentsWhileKeepingFramesAndLooping() {
        val gif = animatedGifWithMetadata()
        val stripped = MediaPipeline.stripOriginalImageMetadata(gif)!!
        assertTrue(MediaPipeline.isGif(stripped))
        assertFalse(stripped.containsAscii("private comment"))
        assertTrue(stripped.containsAscii("NETSCAPE2.0"))
        assertEquals(2, stripped.count { it == 0x2c.toByte() })
        assertEquals(ImageAnimationStatus.ANIMATED, MediaPipeline.imageAnimationStatus(stripped))
    }

    @Test
    fun animatedImageSanitizerDropsGifAndWebpMetadataWithoutFlatteningAnimation() =
        withConfirmedFixtureExif {
            val gif = MediaPipeline.sanitizeAnimatedImageMetadata(animatedGifWithMetadata())!!
            assertFalse(gif.containsAscii("private comment"))
            assertTrue(gif.containsAscii("NETSCAPE2.0"))
            assertEquals(2, gif.count { it == 0x2c.toByte() })
            val (webp, firstFrame, secondFrame) = animatedWebpWithMetadata()
            val sanitizedWebp = MediaPipeline.sanitizeAnimatedImageMetadata(webp)!!
            assertFalse(sanitizedWebp.containsAscii("gps"))
            assertFalse(sanitizedWebp.containsAscii("private xmp"))
            assertFalse(sanitizedWebp.containsAscii("private profile"))
            assertTrue(sanitizedWebp.containsAscii("ANIM"))
            assertTrue(sanitizedWebp.containsSubsequence(firstFrame))
            assertTrue(sanitizedWebp.containsSubsequence(secondFrame))
            assertEquals(ImageAnimationStatus.ANIMATED, MediaPipeline.imageAnimationStatus(sanitizedWebp))
        }

    private fun animatedWebpWithMetadata(): Triple<ByteArray, ByteArray, ByteArray> {
        val firstFrame =
            animatedWebpFrame(
                byteArrayOf(
                    0x2f,
                    0,
                    0,
                    0,
                    0,
                    0x07,
                    0x10,
                    0xfd.toByte(),
                    0x8f.toByte(),
                    0xfe.toByte(),
                    0x07,
                    0x22,
                    0xa2.toByte(),
                    0xff.toByte(),
                    0x01,
                ),
            )
        val secondFrame =
            animatedWebpFrame(
                byteArrayOf(
                    0x2f,
                    0,
                    0,
                    0,
                    0,
                    0x07,
                    0x10,
                    0xd1.toByte(),
                    0xff.toByte(),
                    0xfe.toByte(),
                    0x07,
                    0x22,
                    0xa2.toByte(),
                    0xff.toByte(),
                    0x01,
                ),
            )
        val vp8xPayload = byteArrayOf(0x2e, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        val webpPayload =
            "WEBP".encodeToByteArray() +
                webpChunk("VP8X", vp8xPayload) +
                webpChunk("EXIF", "gps".encodeToByteArray()) +
                webpChunk("XMP ", "private xmp".encodeToByteArray()) +
                webpChunk("ICCP", "private profile".encodeToByteArray()) +
                webpChunk("ANIM", byteArrayOf(0, 0, 0, 0, 0, 0)) +
                firstFrame +
                secondFrame
        val webp = "RIFF".encodeToByteArray() + u32le(webpPayload.size) + webpPayload
        return Triple(webp, firstFrame, secondFrame)
    }

    @Test
    fun originalJpegStrip_continuesFilteringAfterScanAndDropsTrailingBytes() {
        val scan1 = byteArrayOf(0x11, 0xff.toByte(), 0x00, 0x22)
        val scan2 = byteArrayOf(0x33, 0xff.toByte(), 0xd9.toByte())
        val trailingMetadata = jpegSegment(0xe1, "trailing gps".encodeToByteArray())
        val jpeg =
            byteArrayOf(0xff.toByte(), 0xd8.toByte()) +
                jpegSegment(0xda, byteArrayOf(0, 1, 2, 3)) +
                scan1 +
                jpegSegment(0xe1, "progressive gps".encodeToByteArray()) +
                jpegSegment(0xda, byteArrayOf(4, 5, 6, 7)) +
                scan2 +
                trailingMetadata
        val stripped = MediaPipeline.stripOriginalImageMetadata(jpeg)!!
        assertFalse(stripped.containsAscii("progressive gps"))
        assertFalse(stripped.containsAscii("trailing gps"))
        assertTrue(stripped.containsSubsequence(scan1))
        assertTrue(stripped.endsWithSubsequence(scan2))
    }

    @Test
    fun originalPngStrip_dropsTextAndExifChunksButKeepsImageData() {
        val idatPayload = byteArrayOf(9, 8, 7, 6)
        val png =
            pngSignature +
                pngChunk("IHDR", ByteArray(13)) +
                pngChunk("tEXt", "GPS=secret".encodeToByteArray()) +
                pngChunk("eXIf", "camera".encodeToByteArray()) +
                pngChunk("IDAT", idatPayload) +
                pngChunk("IEND", ByteArray(0))
        val stripped = MediaPipeline.stripOriginalImageMetadata(png)!!
        assertFalse(stripped.containsAscii("GPS=secret"))
        assertFalse(stripped.containsAscii("camera"))
        assertTrue(stripped.containsAscii("IHDR"))
        assertTrue(stripped.containsAscii("IDAT"))
        assertTrue(stripped.containsSubsequence(idatPayload))
    }

    @Test
    fun originalWebpStrip_dropsExifAndXmpChunksAndClearsVp8xFlags() {
        val vp8xPayload = byteArrayOf(0x2c, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        val vp8Payload = byteArrayOf(1, 2, 3, 4)
        val webpPayload =
            "WEBP".encodeToByteArray() +
                webpChunk("VP8X", vp8xPayload) +
                webpChunk("EXIF", "gps".encodeToByteArray()) +
                webpChunk("XMP ", "xmp".encodeToByteArray()) +
                webpChunk("ICCP", "device profile".encodeToByteArray()) +
                webpChunk("VP8 ", vp8Payload)
        val webp = "RIFF".encodeToByteArray() + u32le(webpPayload.size) + webpPayload
        val stripped = MediaPipeline.stripOriginalImageMetadata(webp)!!
        assertFalse(stripped.containsAscii("gps"))
        assertFalse(stripped.containsAscii("xmp"))
        assertFalse(stripped.containsAscii("device profile"))
        assertTrue(stripped.containsAscii("VP8 "))
        assertTrue(stripped.containsSubsequence(vp8Payload))
        val vp8xOffset = stripped.indexOfAscii("VP8X")
        assertTrue(vp8xOffset >= 0)
        assertEquals(0, stripped[vp8xOffset + 8].toInt() and 0x2c)
    }

    private fun jpegSegment(
        marker: Int,
        payload: ByteArray,
    ): ByteArray {
        val length = payload.size + 2
        return byteArrayOf(0xff.toByte(), marker.toByte(), (length ushr 8).toByte(), length.toByte()) + payload
    }

    private fun minimalJpegWith(vararg segments: ByteArray): ByteArray =
        byteArrayOf(0xff.toByte(), 0xd8.toByte()) +
            segments.fold(ByteArray(0)) { acc, segment -> acc + segment } +
            jpegSegment(0xda, byteArrayOf(0, 1, 2, 3)) +
            byteArrayOf(0x11, 0x22, 0xff.toByte(), 0xd9.toByte())

    private fun exifOrientationSegment(
        orientation: Int,
        littleEndian: Boolean = false,
    ): ByteArray {
        val tiff =
            if (littleEndian) {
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
            } else {
                byteArrayOf(
                    'M'.code.toByte(),
                    'M'.code.toByte(),
                    0,
                    42,
                    0,
                    0,
                    0,
                    8,
                    0,
                    1,
                    0x01,
                    0x12,
                    0,
                    3,
                    0,
                    0,
                    0,
                    1,
                    0,
                    orientation.toByte(),
                    0,
                    0,
                    0,
                    0,
                    0,
                    0,
                )
            }
        return jpegSegment(0xe1, "Exif\u0000\u0000".encodeToByteArray() + tiff)
    }

    private val pngSignature = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)

    private fun pngChunk(
        type: String,
        payload: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(u32be(payload.size))
        out.write(type.encodeToByteArray())
        out.write(payload)
        val crc = CRC32()
        crc.update(type.encodeToByteArray())
        crc.update(payload)
        out.write(u32be(crc.value.toInt()))
        return out.toByteArray()
    }

    private fun webpChunk(
        type: String,
        payload: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(type.encodeToByteArray())
        out.write(u32le(payload.size))
        out.write(payload)
        if (payload.size % 2 == 1) out.write(0)
        return out.toByteArray()
    }

    private fun animatedWebpFrame(vp8lPayload: ByteArray): ByteArray {
        // ANMF's 16-byte header describes a 1x1 frame at (0, 0), followed by
        // a valid lossless 1x1 WebP frame bitstream.
        val frameHeader = ByteArray(16)
        val frameBitstream = webpChunk("VP8L", vp8lPayload)
        return webpChunk("ANMF", frameHeader + frameBitstream)
    }

    private fun animatedGifWithMetadata(): ByteArray {
        val headerAndScreen =
            "GIF89a".encodeToByteArray() +
                byteArrayOf(0x01, 0x00, 0x01, 0x00, 0x80.toByte(), 0x00, 0x00)
        val globalColors = byteArrayOf(0, 0, 0, 0xff.toByte(), 0xff.toByte(), 0xff.toByte())
        val loop =
            byteArrayOf(0x21, 0xff.toByte(), 0x0b) +
                "NETSCAPE2.0".encodeToByteArray() +
                byteArrayOf(0x03, 0x01, 0x00, 0x00, 0x00)
        val commentBytes = "private comment".encodeToByteArray()
        val comment = byteArrayOf(0x21, 0xfe.toByte(), commentBytes.size.toByte()) + commentBytes + byteArrayOf(0)
        val graphicsControl = byteArrayOf(0x21, 0xf9.toByte(), 0x04, 0, 1, 0, 0, 0)
        val frame = byteArrayOf(0x2c, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x4c, 0x01, 0)
        return headerAndScreen +
            globalColors +
            loop +
            comment +
            graphicsControl +
            frame +
            graphicsControl +
            frame +
            byteArrayOf(0x3b)
    }

    private fun u32be(value: Int): ByteArray =
        byteArrayOf(
            (value ushr 24).toByte(),
            (value ushr 16).toByte(),
            (value ushr 8).toByte(),
            value.toByte(),
        )

    private fun u32le(value: Int): ByteArray =
        byteArrayOf(
            value.toByte(),
            (value ushr 8).toByte(),
            (value ushr 16).toByte(),
            (value ushr 24).toByte(),
        )

    private fun ByteArray.containsAscii(value: String): Boolean = indexOfAscii(value) >= 0

    private fun ByteArray.indexOfAscii(value: String): Int {
        val needle = value.encodeToByteArray()
        if (needle.isEmpty() || needle.size > size) return -1
        for (start in 0..(size - needle.size)) {
            if (needle.indices.all { this[start + it] == needle[it] }) return start
        }
        return -1
    }

    private fun ByteArray.containsSubsequence(needle: ByteArray): Boolean {
        if (needle.isEmpty() || needle.size > size) return false
        for (start in 0..(size - needle.size)) {
            if (needle.indices.all { this[start + it] == needle[it] }) return true
        }
        return false
    }

    private fun ByteArray.startsWithSubsequence(needle: ByteArray): Boolean =
        needle.isNotEmpty() && needle.size <= size && needle.indices.all { this[it] == needle[it] }

    private fun ByteArray.endsWithSubsequence(needle: ByteArray): Boolean =
        needle.isNotEmpty() && needle.size <= size && needle.indices.all { this[size - needle.size + it] == needle[it] }

    // ---- animated image attachment detection --------------------------------

    @Test
    fun isAnimatedImageAttachment_gifMime_returnsTrue() {
        assertTrue(MediaPipeline.isAnimatedImageAttachment("image/gif", ByteArray(0)))
    }

    @Test
    fun isAnimatedImageAttachment_staticWebp_returnsFalse() {
        val staticWebp =
            "RIFF".encodeToByteArray() +
                u32le(24) +
                "WEBP".encodeToByteArray() +
                webpChunk("VP8 ", byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0))
        assertFalse(MediaPipeline.isAnimatedImageAttachment("image/webp", staticWebp))
    }

    @Test
    fun isAnimatedImageAttachment_animatedWebp_returnsTrue() {
        val animatedWebp =
            "RIFF".encodeToByteArray() +
                u32le(20) +
                "WEBP".encodeToByteArray() +
                webpChunk("ANIM", byteArrayOf(0, 0, 0, 0))
        assertTrue(MediaPipeline.isAnimatedImageAttachment("image/webp", animatedWebp))
    }

    @Test
    fun canSeedStaticThumbnailFromMediaType_skipsByteDependentAnimatedFormats() {
        assertFalse(MediaPipeline.canSeedStaticThumbnailFromMediaType("image/gif"))
        assertFalse(MediaPipeline.canSeedStaticThumbnailFromMediaType("image/webp"))
        assertFalse(MediaPipeline.canSeedStaticThumbnailFromMediaType("application/octet-stream"))
        assertFalse(MediaPipeline.canSeedStaticThumbnailFromMediaType("   "))
    }

    @Test
    fun canSeedStaticThumbnailFromMediaType_allowsKnownStaticImageFormats() {
        assertTrue(MediaPipeline.canSeedStaticThumbnailFromMediaType("image/jpeg"))
        assertTrue(MediaPipeline.canSeedStaticThumbnailFromMediaType("IMAGE/PNG"))
    }

    @Test
    fun isGif_recognizesGif89aHeader() {
        val header = "GIF89a".toByteArray(Charsets.US_ASCII)
        assertTrue(MediaPipeline.isGif(header))
    }

    @Test
    fun hasWebpAnimChunk_detectsAnimFourCc() {
        val animatedWebp =
            "RIFF".encodeToByteArray() +
                u32le(20) +
                "WEBP".encodeToByteArray() +
                webpChunk("ANIM", byteArrayOf(0, 0, 0, 0))
        assertTrue(MediaPipeline.hasWebpAnimChunk(animatedWebp))
    }

    @Test
    fun sniffImageMediaType_recognizesJpegPngWebpGifFromHeaders() {
        val jpegHeader = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte())
        assertEquals("image/jpeg", MediaPipeline.sniffImageMediaType(jpegHeader))
        assertEquals("image/png", MediaPipeline.sniffImageMediaType(pngSignature + byteArrayOf(0x00)))
        val webp =
            "RIFF".encodeToByteArray() +
                u32le(0) +
                "WEBP".encodeToByteArray()
        assertEquals("image/webp", MediaPipeline.sniffImageMediaType(webp))
        assertEquals("image/gif", MediaPipeline.sniffImageMediaType("GIF89a".encodeToByteArray()))
    }

    @Test
    fun sniffImageMediaType_returnsNullForNonImageBytes() {
        assertEquals(null, MediaPipeline.sniffImageMediaType("%PDF-1.4".encodeToByteArray()))
        assertEquals(null, MediaPipeline.sniffImageMediaType(byteArrayOf(0x00, 0x01, 0x02)))
        assertEquals(null, MediaPipeline.sniffImageMediaType(ByteArray(0)))
    }

    @Test
    fun hasWebpAnimChunk_returnsFalseForOversizedChunkWithoutThrowing() {
        val craftedWebp =
            "RIFF".encodeToByteArray() +
                u32le(20) +
                "WEBP".encodeToByteArray() +
                "VP8 ".encodeToByteArray() +
                byteArrayOf(0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0x7f)
        assertFalse(MediaPipeline.hasWebpAnimChunk(craftedWebp))
    }

    /** These literal containers have normal orientation; this fixture never decodes pixels. */
    private fun withConfirmedFixtureExif(block: () -> Unit) {
        dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder.installTestTransport(
            object : dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport {
                override fun decode(
                    bytes: ByteArray,
                    edge: Int,
                    oriented: Boolean,
                    operation: Int,
                ): android.graphics.Bitmap? = null

                override fun inspect(bytes: ByteArray): dev.ipf.whitenoise.android.media.sandbox.ImageInspection? = null

                override fun exif(bytes: ByteArray): Int = MediaPipeline.EXIF_ORIENTATION_NORMAL
            },
        )
        try {
            block()
        } finally {
            dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
                .installTestTransport(null)
        }
    }
}
