@file:Suppress("MagicNumber") // Synthetic JPEG/PNG/WebP/PDF container fixtures follow their wire specs.

package dev.ipf.whitenoise.android.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.audio.minimalCleanM4aBytes
import dev.ipf.whitenoise.android.audio.taggedVoiceM4aBytes
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataField
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataRefusal
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataResult
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataScrubber
import org.junit.Assert.assertArrayEquals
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
import java.awt.color.ColorSpace
import java.awt.color.ICC_Profile
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32

/** Verifies voice-note ISO BMFF scrubbing and strict allowlist image/PDF-JPEG metadata strippers (#5133). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoiceAndAllowlistMetadataScrubTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun voiceDraftCommitScrubsM4aTimestampsAndAndroidVersionAndFailsClosedOnMalformedInput() {
        val store = VoiceDraftStore(folder.root)
        val key = VoiceNoteKey("account-a", "11".repeat(32))
        val audioPayload = "voice-aac-sample-bytes".toByteArray(Charsets.UTF_8)
        val rawM4a = taggedVoiceM4aBytes(audioPayload, "com.android.version\u0000Android 15")
        val recorded = File(store.recordingDirectory(key), "voice-1.m4a").apply { writeBytes(rawM4a) }

        val draft = checkNotNull(store.commit(key, recorded, 2_500L, null))
        assertFalse(recorded.exists())
        val storedBytes = checkNotNull(VoiceDraftStore.readAudioBytes(draft.file))
        val ascii = String(storedBytes, Charsets.ISO_8859_1)
        assertFalse("com.android.version must be stripped", "com.android.version" in ascii)
        assertFalse("Android 15 tag must be stripped", "Android 15" in ascii)
        assertTrue("audio payload must survive", "voice-aac-sample-bytes" in ascii)
        assertIsoHeaderTimesZeroed(storedBytes)

        val malformed = File(store.recordingDirectory(key), "voice-bad.m4a").apply { writeText("not an m4a") }
        assertNull("malformed take must fail closed", store.commit(key, malformed, 1_000L, null))
        assertFalse("rejected take must not remain on disk", malformed.exists())
    }

    @Test
    fun jpegAllowlistDropsApp0ThumbnailsJfxxJpgExtensionsAndUnknownMarkersWhileDecodingCleanly() {
        val validJpeg = encodeBitmap(Bitmap.CompressFormat.JPEG)
        val standardJfif = "JFIF\u0000".encodeToByteArray() + byteArrayOf(1, 1, 0, 0, 1, 0, 1, 0, 0)
        val jfifThumb =
            "JFIF\u0000".encodeToByteArray() + byteArrayOf(1, 1, 0, 0, 1, 0, 1, 1, 1) +
                "JFIF-THUMB-SECRET".encodeToByteArray()
        val jfxx = "JFXX\u0000".encodeToByteArray() + byteArrayOf(0x10) + "JFXX-THUMB-SECRET".encodeToByteArray()
        val realIcc = ICC_Profile.getInstance(ColorSpace.CS_sRGB).data
        val splitAt = realIcc.size / 2
        val iccChunk1 = "ICC_PROFILE\u0000\u0001\u0002".encodeToByteArray() + realIcc.copyOfRange(0, splitAt)
        val iccChunk2 = "ICC_PROFILE\u0000\u0002\u0002".encodeToByteArray() + realIcc.copyOfRange(splitAt, realIcc.size)
        val validAdobe = "Adobe".encodeToByteArray() + byteArrayOf(0, 100, 0, 0, 0, 0, 1)
        val injected =
            injectAfterSoi(
                stripApp2(validJpeg),
                jpegSegment(0xe0, standardJfif),
                jpegSegment(0xe0, jfifThumb),
                jpegSegment(0xe0, jfxx),
                jpegSegment(0xe2, iccChunk1),
                jpegSegment(0xe2, iccChunk2),
                jpegSegment(0xe2, "MPF\u0000MPF-SECRET".encodeToByteArray()),
                jpegSegment(0xee, validAdobe),
                jpegSegment(0xee, "NOT-ADOBE-SECRET".encodeToByteArray()),
                jpegSegment(0xf0, "JPG0-SECRET".encodeToByteArray()),
                jpegSegment(0xfd, "JPG13-SECRET".encodeToByteArray()),
                jpegSegment(0xde, "DHP-UNKNOWN-SECRET".encodeToByteArray()),
            )
        val stripped = requireNotNull(stripJpegMetadata(injected))
        val text = String(stripped, Charsets.ISO_8859_1)
        assertTrue("standard thumbnail-free JFIF stays", "JFIF\u0000" in text)
        assertTrue("real assembled ICC APP2 stays", "acsp" in text)
        assertTrue("standard Adobe APP14 stays", "Adobe" in text)
        listOf(
            "JFIF-THUMB-SECRET",
            "JFXX-THUMB-SECRET",
            "MPF-SECRET",
            "NOT-ADOBE-SECRET",
            "JPG0-SECRET",
            "JPG13-SECRET",
            "DHP-UNKNOWN-SECRET",
        ).forEach { canary -> assertFalse("$canary must be dropped", canary in text) }
        val decoded = BitmapFactory.decodeByteArray(stripped, 0, stripped.size)
        assertNotNull("stripped JPEG must decode", decoded)
        decoded?.recycle()
    }

    @Test
    fun jpegAllowlistDropsInvalidIncompleteOrTrailingIccApp2Segments() {
        val validJpeg = encodeBitmap(Bitmap.CompressFormat.JPEG)
        val realIcc = ICC_Profile.getInstance(ColorSpace.CS_sRGB).data
        assertTrue("real sRGB ICC profile must validate", isValidIccProfileBytes(realIcc))
        assertTrue(
            "real gray ICC profile must validate",
            isValidIccProfileBytes(ICC_Profile.getInstance(ColorSpace.CS_GRAY).data),
        )
        val splitAt = realIcc.size / 2
        val iccChunk1 = "ICC_PROFILE\u0000\u0001\u0002".encodeToByteArray() + realIcc.copyOfRange(0, splitAt)
        val incompleteRgbProfile = incompleteRgbDisplayIccProfile("INCOMPLETE-RGB-ICC-SECRET")
        val invalidIccCases =
            listOf(
                listOf("ICC_PROFILE\u0000\u0001\u0001ARBITRARY-ICC-SECRET".encodeToByteArray()),
                listOf(iccChunk1),
                listOf(
                    "ICC_PROFILE\u0000\u0001\u0001".encodeToByteArray() +
                        realIcc +
                        "TRAILING-ICC-SECRET".encodeToByteArray(),
                ),
                listOf(
                    "ICC_PROFILE\u0000\u0001\u0001".encodeToByteArray() +
                        realIcc.copyOf().apply { this[36] = 'X'.code.toByte() },
                ),
                listOf("ICC_PROFILE\u0000\u0001\u0001".encodeToByteArray() + incompleteRgbProfile),
            )
        val cleanBase = stripApp2(validJpeg)
        invalidIccCases.forEach { segments ->
            val candidate = injectAfterSoi(cleanBase, *segments.map { jpegSegment(0xe2, it) }.toTypedArray())
            val scrubbed = requireNotNull(stripJpegMetadata(candidate))
            val scrubbedText = String(scrubbed, Charsets.ISO_8859_1)
            assertFalse("invalid APP2 ICC segment must be dropped", "ICC_PROFILE\u0000" in scrubbedText)
            assertFalse("ARBITRARY-ICC-SECRET" in scrubbedText)
            assertFalse("TRAILING-ICC-SECRET" in scrubbedText)
            assertFalse("INCOMPLETE-RGB-ICC-SECRET" in scrubbedText)
        }
    }

    @Test
    fun pngAllowlistDropsIccpDsigJumdAndPrivateChunksWhilePreservingRenderingAndDecoding() {
        val basePng = encodeBitmap(Bitmap.CompressFormat.PNG)
        val injected =
            injectPngChunksBeforeIend(
                basePng,
                pngChunk("sRGB", byteArrayOf(0)),
                pngChunk("gAMA", byteArrayOf(0, 0, 0xB1.toByte(), 0x8F.toByte())),
                pngChunk("iCCP", "DEVICE-ICC-SECRET".encodeToByteArray()),
                pngChunk("dSIG", "DSIG-SECRET".encodeToByteArray()),
                pngChunk("jUMD", "JUMD-C2PA-SECRET".encodeToByteArray()),
                pngChunk("c2pa", "C2PA-SECRET".encodeToByteArray()),
                pngChunk("caNv", "CANV-SECRET".encodeToByteArray()),
                pngChunk("vpAg", "VPAG-SECRET".encodeToByteArray()),
                pngChunk("prVw", "PRVW-SECRET".encodeToByteArray()),
                pngChunk("orNT", "ORNT-SECRET".encodeToByteArray()),
                pngChunk("pHYs", byteArrayOf(0, 0, 0x0e, 0xc3.toByte(), 0, 0, 0x0e, 0xc3.toByte(), 1)),
                pngChunk("zzPr", "PROPRIETARY-SECRET".encodeToByteArray()),
            )
        val stripped = requireNotNull(stripPngMetadata(injected))
        val text = String(stripped, Charsets.ISO_8859_1)
        assertTrue("sRGB chunk kept", "sRGB" in text)
        assertTrue("gAMA chunk kept", "gAMA" in text)
        listOf(
            "DEVICE-ICC-SECRET",
            "DSIG-SECRET",
            "JUMD-C2PA-SECRET",
            "C2PA-SECRET",
            "CANV-SECRET",
            "VPAG-SECRET",
            "PRVW-SECRET",
            "ORNT-SECRET",
            "PROPRIETARY-SECRET",
        ).forEach { canary -> assertFalse("$canary must be dropped", canary in text) }
        assertFalse("pHYs chunk dropped", "pHYs" in text)
        val decoded = BitmapFactory.decodeByteArray(stripped, 0, stripped.size)
        assertNotNull("stripped PNG must decode", decoded)
        decoded?.recycle()
    }

    @Test
    fun webpAllowlistDropsListJunkC2paAndUnknownChunksWhileKeepingRenderingChunks() {
        val vp8xPayload = byteArrayOf(0x2e, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        val vp8Payload = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val body =
            "WEBP".encodeToByteArray() +
                webpChunk("VP8X", vp8xPayload) +
                webpChunk("LIST", "INFO-LIST-SECRET".encodeToByteArray()) +
                webpChunk("JUNK", "JUNK-SECRET".encodeToByteArray()) +
                webpChunk("C2PA", "C2PA-WEBP-SECRET".encodeToByteArray()) +
                webpChunk("JUMD", "JUMD-WEBP-SECRET".encodeToByteArray()) +
                webpChunk("PROP", "PROPRIETARY-WEBP".encodeToByteArray()) +
                webpChunk("VP8 ", vp8Payload)
        val webp = "RIFF".encodeToByteArray() + u32le(body.size) + body

        val stripped = requireNotNull(stripWebpMetadata(webp))
        val text = String(stripped, Charsets.ISO_8859_1)
        assertTrue("VP8X stays", "VP8X" in text)
        assertTrue("VP8  stays", "VP8 " in text)
        listOf("INFO-LIST-SECRET", "JUNK-SECRET", "C2PA-WEBP-SECRET", "JUMD-WEBP-SECRET", "PROPRIETARY-WEBP")
            .forEach { canary -> assertFalse("$canary must be dropped", canary in text) }
    }

    @Test
    fun animatedWebpStripsNestedAnmfMetadataSubchunksRecalculatesLengthsAndStillAnimates() {
        val frameHeader = ByteArray(16)
        val frame1WithMeta =
            webpChunk(
                "ANMF",
                frameHeader +
                    webpChunk("VP8L", SAMPLE_VP8L_FRAME_1) +
                    webpChunk("PROP", "ANMF-PROP-SECRET-1".encodeToByteArray()),
            )
        val frame2WithMeta =
            webpChunk(
                "ANMF",
                frameHeader +
                    webpChunk("VP8L", SAMPLE_VP8L_FRAME_2) +
                    webpChunk("C2PA", "ANMF-C2PA-SECRET-2".encodeToByteArray()),
            )
        val animatedWithNestedMeta =
            animatedWebp(byteArrayOf(0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0), frame1WithMeta, frame2WithMeta)

        assertEquals(ImageAnimationStatus.ANIMATED, MediaPipeline.imageAnimationStatus(animatedWithNestedMeta))

        val stripped = requireNotNull(stripWebpMetadata(animatedWithNestedMeta))
        val text = String(stripped, Charsets.ISO_8859_1)
        assertFalse("nested PROP subchunk must be stripped", "ANMF-PROP-SECRET-1" in text)
        assertFalse("nested C2PA subchunk must be stripped", "ANMF-C2PA-SECRET-2" in text)
        assertEquals((stripped.size - 8).toLong(), u32le(stripped, 4))
        assertEquals(ImageAnimationStatus.ANIMATED, MediaPipeline.imageAnimationStatus(stripped))
        val expectedFrame1 = webpChunk("ANMF", frameHeader + webpChunk("VP8L", SAMPLE_VP8L_FRAME_1))
        val expectedFrame2 = webpChunk("ANMF", frameHeader + webpChunk("VP8L", SAMPLE_VP8L_FRAME_2))
        val expectedWebp =
            animatedWebp(byteArrayOf(0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0), expectedFrame1, expectedFrame2)
        assertArrayEquals(
            "rebuilt ANMF frames and VP8L payloads must match exact scrubbed layout",
            expectedWebp,
            stripped,
        )
    }

    @Test
    fun pngRejectsNonemptyIendAndWebpRejectsOversizedAnimAndZeroesAnmfSubchunkPadding() {
        val validPng = encodeBitmap(Bitmap.CompressFormat.PNG)
        val iendOffset = validPng.size - 12
        val pngWithNonemptyIend =
            validPng.copyOfRange(0, iendOffset) +
                pngChunk("IEND", "TAIL-SECRET".encodeToByteArray())
        assertNull("nonempty PNG IEND chunk must fail closed", stripPngMetadata(pngWithNonemptyIend))

        val oversizedAnimWebp =
            ByteArrayOutputStream()
                .apply {
                    val body =
                        "WEBP".encodeToByteArray() +
                            webpChunk("VP8X", byteArrayOf(0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0)) +
                            webpChunk("ANIM", ByteArray(6) + "ANIM-SECRET".encodeToByteArray()) +
                            webpChunk("ANMF", ByteArray(16) + webpChunk("VP8L", SAMPLE_VP8L_FRAME_1))
                    write("RIFF".encodeToByteArray())
                    write(u32le(body.size))
                    write(body)
                }.toByteArray()
        assertNull("ANIM chunk longer than 6 bytes must fail closed", stripWebpMetadata(oversizedAnimWebp))

        // Odd-length VP8L subchunk inside ANMF whose trailing padding byte is nonzero (0x5a).
        val oddVp8l = byteArrayOf(0x2f, 0x01, 0x02)
        val rawOddSubchunk =
            "VP8L".encodeToByteArray() + u32le(oddVp8l.size) + oddVp8l + byteArrayOf(0x5a)
        val frameWithNonzeroPad = webpChunk("ANMF", ByteArray(16) + rawOddSubchunk)
        val paddedWebp = animatedWebp(byteArrayOf(0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0), frameWithNonzeroPad)
        val scrubbed = requireNotNull(stripWebpMetadata(paddedWebp))
        val expectedCleanSubchunk = webpChunk("VP8L", oddVp8l)
        val expectedClean =
            animatedWebp(
                byteArrayOf(0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0),
                webpChunk("ANMF", ByteArray(16) + expectedCleanSubchunk),
            )
        assertArrayEquals("nonzero ANMF subchunk padding byte must be rewritten as zero", expectedClean, scrubbed)
    }

    @Test
    fun animatedWebpAnmfPreservesAlphAndVp8WhileDiscardingUnknownSubchunks() {
        val vp8WithAlpha =
            webpChunk(
                "ANMF",
                ByteArray(16) +
                    webpChunk("ALPH", byteArrayOf(0, 0xff.toByte())) +
                    webpChunk("VP8 ", byteArrayOf(0x11, 0x22, 0x33, 0x44)) +
                    webpChunk("JUMD", "ANMF-JUMD-SECRET".encodeToByteArray()),
            )
        val alphaWebp = animatedWebp(byteArrayOf(0x12, 0, 0, 0, 0, 0, 0, 0, 0, 0), vp8WithAlpha)
        val strippedAlpha = requireNotNull(stripWebpMetadata(alphaWebp))
        val alphaText = String(strippedAlpha, Charsets.ISO_8859_1)
        assertTrue("ALPH subchunk kept", "ALPH" in alphaText)
        assertTrue("VP8  subchunk kept", "VP8 " in alphaText)
        assertFalse("nested JUMD subchunk dropped", "ANMF-JUMD-SECRET" in alphaText)
        assertEquals((strippedAlpha.size - 8).toLong(), u32le(strippedAlpha, 4))
    }

    private fun animatedWebp(
        vp8xPayload: ByteArray,
        vararg frames: ByteArray,
    ): ByteArray {
        val body =
            ByteArrayOutputStream()
                .apply {
                    write("WEBP".encodeToByteArray())
                    write(webpChunk("VP8X", vp8xPayload))
                    write(webpChunk("ANIM", byteArrayOf(0, 0, 0, 0, 0, 0)))
                    frames.forEach(::write)
                }.toByteArray()
        return "RIFF".encodeToByteArray() + u32le(body.size) + body
    }

    @Test
    fun pdfJpegScrubberBlanksThumbnailsNonIccApp2NonAdobeApp14AndJpgMarkersAndRefusesUnknown() {
        val jfifThumb =
            "JFIF\u0000".encodeToByteArray() + byteArrayOf(1, 1, 0, 0, 1, 0, 1, 2, 2) +
                "PDF-JFIF-THUMB".encodeToByteArray()
        val jfxx = "JFXX\u0000".encodeToByteArray() + byteArrayOf(0x10) + "PDF-JFXX-THUMB".encodeToByteArray()
        val realIcc = ICC_Profile.getInstance(ColorSpace.CS_sRGB).data
        val splitAt = realIcc.size / 2
        val validIcc1 = "ICC_PROFILE\u0000\u0001\u0002".encodeToByteArray() + realIcc.copyOfRange(0, splitAt)
        val validIcc2 = "ICC_PROFILE\u0000\u0002\u0002".encodeToByteArray() + realIcc.copyOfRange(splitAt, realIcc.size)
        val validAdobe = "Adobe".encodeToByteArray() + byteArrayOf(0, 100, 0, 0, 0, 0, 1)
        val jpeg =
            byteArrayOf(0xff.toByte(), 0xd8.toByte()) +
                jpegSegment(0xe0, jfifThumb) +
                jpegSegment(0xe0, jfxx) +
                jpegSegment(0xe2, validIcc1) +
                jpegSegment(0xe2, validIcc2) +
                jpegSegment(0xe2, "MPF\u0000PDF-MPF-SECRET".encodeToByteArray()) +
                jpegSegment(0xee, validAdobe) +
                jpegSegment(0xee, "PDF-BAD-ADOBE".encodeToByteArray()) +
                jpegSegment(0xf1, "PDF-JPG1-SECRET".encodeToByteArray()) +
                jpegSegment(0xdb, byteArrayOf(0, 1, 2, 3)) +
                jpegSegment(0xc0, byteArrayOf(8, 0, 1, 0, 1, 1, 1, 0x11, 0)) +
                jpegSegment(0xda, byteArrayOf(1, 1, 0, 0, 0x3f, 0)) +
                byteArrayOf(0x12, 0x34, 0xff.toByte(), 0xd9.toByte())
        val pdf = minimalJpegPdf(jpeg)
        val scrubbed = pdf.copyOf()

        val result = PdfMetadataScrubber.scrub(scrubbed) as PdfMetadataResult.Scrubbed
        assertTrue(PdfMetadataField.PhotoData in result.fields)
        assertEquals(pdf.size, scrubbed.size)
        val text = String(scrubbed, Charsets.ISO_8859_1)
        assertTrue("JFIF header stays", "JFIF\u0000" in text)
        assertTrue("real ICC profile stays", "acsp" in text)
        assertTrue("valid Adobe stays", "Adobe" in text)
        listOf("PDF-JFIF-THUMB", "PDF-JFXX-THUMB", "PDF-MPF-SECRET", "PDF-BAD-ADOBE", "PDF-JPG1-SECRET")
            .forEach { canary -> assertFalse("$canary must be blanked", canary in text) }
        assertEquals(PdfMetadataResult.Clean, PdfMetadataScrubber.inspect(scrubbed))

        val unknownMarkerJpeg =
            byteArrayOf(0xff.toByte(), 0xd8.toByte()) +
                jpegSegment(0xde, "UNKNOWN-DHP".encodeToByteArray()) +
                byteArrayOf(0xff.toByte(), 0xd9.toByte())
        val refusedPdf = minimalJpegPdf(unknownMarkerJpeg)
        assertEquals(PdfMetadataResult.Refused(PdfMetadataRefusal.Unsupported), PdfMetadataScrubber.inspect(refusedPdf))
    }

    @Test
    fun pdfJpegScrubberRejectsInvalidAndIncompleteIccProfiles() {
        // Invalid ICC_PROFILE APP2 payloads (raw garbage or header+tag-table shell without color transforms)
        // inside a PDF JPEG must be detected by inspect and blanked in place by scrub.
        val incompleteApp2 =
            "ICC_PROFILE\u0000\u0001\u0001".encodeToByteArray() +
                incompleteRgbDisplayIccProfile("PDF-INCOMPLETE-RGB-ICC-SECRET")
        listOf(
            "PDF-FAKE-ICC-SECRET" to "ICC_PROFILE\u0000\u0001\u0001PDF-FAKE-ICC-SECRET".encodeToByteArray(),
            "PDF-INCOMPLETE-RGB-ICC-SECRET" to incompleteApp2,
        ).forEach { (canary, app2Payload) ->
            val fakeIccJpeg =
                byteArrayOf(0xff.toByte(), 0xd8.toByte()) +
                    jpegSegment(0xe2, app2Payload) +
                    jpegSegment(0xdb, byteArrayOf(0, 1, 2, 3)) +
                    jpegSegment(0xc0, byteArrayOf(8, 0, 1, 0, 1, 1, 1, 0x11, 0)) +
                    jpegSegment(0xda, byteArrayOf(1, 1, 0, 0, 0x3f, 0)) +
                    byteArrayOf(0x12, 0x34, 0xff.toByte(), 0xd9.toByte())
            val fakeIccPdf = minimalJpegPdf(fakeIccJpeg)
            val inspected = PdfMetadataScrubber.inspect(fakeIccPdf) as PdfMetadataResult.Removable
            assertTrue(PdfMetadataField.PhotoData in inspected.fields)
            val scrubbedFakeIcc = fakeIccPdf.copyOf()
            val fakeResult = PdfMetadataScrubber.scrub(scrubbedFakeIcc) as PdfMetadataResult.Scrubbed
            assertTrue(PdfMetadataField.PhotoData in fakeResult.fields)
            assertEquals(fakeIccPdf.size, scrubbedFakeIcc.size)
            val fakeText = String(scrubbedFakeIcc, Charsets.ISO_8859_1)
            assertFalse("invalid APP2 ICC must be blanked in PDF", canary in fakeText)
            assertFalse("invalid APP2 ICC header must be blanked in PDF", "ICC_PROFILE\u0000" in fakeText)
            assertEquals(PdfMetadataResult.Clean, PdfMetadataScrubber.inspect(scrubbedFakeIcc))
        }
    }

    @Test
    fun minimalCleanVoiceM4aScrubsWithoutChangingBytes() {
        val clean = minimalCleanM4aBytes("hello-voice".toByteArray())
        val copy = clean.copyOf()
        assertTrue(VideoMetadataScrubber.scrub(copy) is VideoScrubResult.Scrubbed)
        assertArrayEquals(clean, copy)
    }

    private fun assertIsoHeaderTimesZeroed(bytes: ByteArray) {
        val text = String(bytes, Charsets.ISO_8859_1)
        listOf("mvhd", "tkhd", "mdhd").forEach { box ->
            val offset = text.indexOf(box)
            assertTrue("missing $box box", offset >= 4)
            val timeStart = offset + 8
            val times = bytes.copyOfRange(timeStart, timeStart + 8)
            assertTrue("$box timestamps must be zeroed", times.all { it == 0.toByte() })
        }
    }

    private fun encodeBitmap(format: Bitmap.CompressFormat): ByteArray {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLUE)
        return try {
            ByteArrayOutputStream().use { out ->
                assertTrue(bitmap.compress(format, 90, out))
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun stripApp2(jpeg: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(jpeg.size)
        out.write(jpeg, 0, 2)
        var pos = 2
        var done = false
        while (!done && pos < jpeg.size && u8(jpeg, pos) == 0xff) {
            val start = pos
            while (pos < jpeg.size && u8(jpeg, pos) == 0xff) pos++
            if (pos >= jpeg.size) {
                done = true
            } else {
                val marker = u8(jpeg, pos++)
                if (marker == 0xd9 || marker == 0xda) {
                    out.write(jpeg, start, jpeg.size - start)
                    done = true
                } else {
                    val length = u16be(jpeg, pos)
                    val end = pos + length
                    if (marker != 0xe2) out.write(jpeg, start, end - start)
                    pos = end
                }
            }
        }
        return out.toByteArray()
    }

    private fun injectAfterSoi(
        jpeg: ByteArray,
        vararg segments: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(jpeg, 0, 2)
        segments.forEach(out::write)
        out.write(jpeg, 2, jpeg.size - 2)
        return out.toByteArray()
    }

    private fun injectPngChunksBeforeIend(
        png: ByteArray,
        vararg chunks: ByteArray,
    ): ByteArray {
        val iendOffset = png.size - 12
        val out = ByteArrayOutputStream()
        out.write(png, 0, iendOffset)
        chunks.forEach(out::write)
        out.write(png, iendOffset, 12)
        return out.toByteArray()
    }

    private fun jpegSegment(
        marker: Int,
        payload: ByteArray,
    ): ByteArray {
        val length = payload.size + 2
        return byteArrayOf(0xff.toByte(), marker.toByte(), (length ushr 8).toByte(), length.toByte()) + payload
    }

    private fun pngChunk(
        type: String,
        data: ByteArray,
    ): ByteArray {
        val typeBytes = type.toByteArray(Charsets.ISO_8859_1)
        val crc =
            CRC32()
                .apply {
                    update(typeBytes)
                    update(data)
                }.value
                .toInt()
        return u32be(data.size) + typeBytes + data + u32be(crc)
    }

    private fun webpChunk(
        type: String,
        data: ByteArray,
    ): ByteArray {
        val pad = if (data.size and 1 == 1) byteArrayOf(0) else ByteArray(0)
        return type.toByteArray(Charsets.ISO_8859_1) + u32le(data.size) + data + pad
    }

    private fun minimalJpegPdf(jpeg: ByteArray): ByteArray {
        val head =
            "%PDF-1.7\n1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj\n" +
                "2 0 obj << /Type /Pages /Kids [3 0 R] /Count 1 >> endobj\n" +
                "3 0 obj << /Type /Page /Parent 2 0 R /Resources << /XObject << /Im0 4 0 R >> >> >> endobj\n" +
                "4 0 obj << /Type /XObject /Subtype /Image /Filter /DCTDecode /Length ${jpeg.size} >> stream\n"
        val tail = "\nendstream endobj\ntrailer << /Root 1 0 R >>\n%%EOF\n"
        return head.toByteArray(Charsets.ISO_8859_1) + jpeg + tail.toByteArray(Charsets.ISO_8859_1)
    }

    /** Builds an RGB display ICC shell with valid header, `wtpt` and `desc` tag table, but no color-transform tags. */
    private fun incompleteRgbDisplayIccProfile(canary: String): ByteArray {
        val wtptData =
            "XYZ \u0000\u0000\u0000\u0000".encodeToByteArray() +
                u32be(0x0000f6d6) +
                u32be(0x00010000) +
                u32be(0x0000d32d)
        val rawDesc = "text\u0000\u0000\u0000\u0000".encodeToByteArray() + canary.encodeToByteArray()
        val descPad = (4 - (rawDesc.size and 3)) and 3
        val descData = rawDesc + ByteArray(descPad)
        val tagTableEnd = 128 + 4 + 2 * 12
        val wtptOffset = tagTableEnd
        val descOffset = wtptOffset + wtptData.size
        val totalSize = descOffset + descData.size
        val header = ByteArray(128)
        u32be(totalSize).copyInto(header, 0)
        header[8] = 2
        "mntr".encodeToByteArray().copyInto(header, 12)
        "RGB ".encodeToByteArray().copyInto(header, 16)
        "XYZ ".encodeToByteArray().copyInto(header, 20)
        "acsp".encodeToByteArray().copyInto(header, 36)
        return header +
            u32be(2) +
            "wtpt".encodeToByteArray() +
            u32be(wtptOffset) +
            u32be(wtptData.size) +
            "desc".encodeToByteArray() +
            u32be(descOffset) +
            u32be(rawDesc.size) +
            wtptData +
            descData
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

    private companion object {
        val SAMPLE_VP8L_FRAME_1 =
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
            )

        val SAMPLE_VP8L_FRAME_2 =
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
            )
    }
}
