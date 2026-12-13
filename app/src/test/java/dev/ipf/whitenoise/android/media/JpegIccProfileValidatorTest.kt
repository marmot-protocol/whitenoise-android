@file:Suppress("MagicNumber") // Synthetic ICC/JPEG/PDF container fixtures follow their wire specs.

package dev.ipf.whitenoise.android.media

import dev.ipf.whitenoise.android.media.pdf.PdfMetadataField
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataResult
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataScrubber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.color.ColorSpace
import java.awt.color.ICC_Profile

/**
 * Verifies `mAB`/`mBA` ICC profiles with unequal input/output channel counts require a CLUT per
 * ICC.1:2022 sections 10.12.5 and 10.13.5, and that both JPEG scrubbers remove malformed APP2 payloads (#5133).
 */
class JpegIccProfileValidatorTest {
    @Test
    fun lutAbProfileWithUnequalChannelsRequiresClutInBothJpegScrubbers() {
        val validProfile = cmykLutAbProfile("CMYK-VALID-CLUT", includeA2BClut = true, includeB2AClut = true)
        assertTrue("CMYK mAB/mBA profile with CLUTs must validate", isValidIccProfileBytes(validProfile))

        val missingA2BClut = cmykLutAbProfile("CMYK-NO-A2B-CLUT", includeA2BClut = false, includeB2AClut = true)
        val missingB2AClut = cmykLutAbProfile("CMYK-NO-B2A-CLUT", includeA2BClut = true, includeB2AClut = false)
        listOf(
            "CMYK-NO-A2B-CLUT" to missingA2BClut,
            "CMYK-NO-B2A-CLUT" to missingB2AClut,
        ).forEach { (canary, profile) ->
            assertFalse("$canary must fail ICC validation", isValidIccProfileBytes(profile))

            val app2Payload = "ICC_PROFILE\u0000\u0001\u0001".encodeToByteArray() + profile
            val jpeg = minimalJpegWithApp2(app2Payload)

            val strippedJpeg = requireNotNull(stripJpegMetadata(jpeg))
            val strippedText = String(strippedJpeg, Charsets.ISO_8859_1)
            assertFalse("image JPEG scrubber must strip $canary", canary in strippedText)
            assertFalse("image JPEG scrubber must strip invalid APP2 ICC header", "ICC_PROFILE\u0000" in strippedText)

            val pdf = minimalJpegPdf(jpeg)
            val inspected = PdfMetadataScrubber.inspect(pdf) as PdfMetadataResult.Removable
            assertTrue(PdfMetadataField.PhotoData in inspected.fields)
            val scrubbedPdf = pdf.copyOf()
            val scrubbed = PdfMetadataScrubber.scrub(scrubbedPdf) as PdfMetadataResult.Scrubbed
            assertTrue(PdfMetadataField.PhotoData in scrubbed.fields)
            assertEquals(pdf.size, scrubbedPdf.size)
            val pdfText = String(scrubbedPdf, Charsets.ISO_8859_1)
            assertFalse("PDF JPEG scrubber must blank $canary", canary in pdfText)
            assertFalse("PDF JPEG scrubber must blank invalid APP2 ICC header", "ICC_PROFILE\u0000" in pdfText)
            assertEquals(PdfMetadataResult.Clean, PdfMetadataScrubber.inspect(scrubbedPdf))
        }
    }

    @Test
    fun rejectsRgbMatrixTrcWithLabPcsTrailingLutAbBytesAndOverlappingIccTags() {
        val srgb = ICC_Profile.getInstance(ColorSpace.CS_sRGB).data
        assertTrue("baseline real sRGB profile must validate", isValidIccProfileBytes(srgb))

        val rgbWithLabPcs = srgb.copyOf()
        "Lab ".encodeToByteArray().copyInto(rgbWithLabPcs, 20)
        assertFalse("RGB matrix/TRC profile with Lab PCS must be rejected", isValidIccProfileBytes(rgbWithLabPcs))

        val trailingLutProfile =
            cmykLutAbProfile(
                canary = "CMYK-TRAILING",
                includeA2BClut = true,
                includeB2AClut = true,
                extraA2bTrailingBytes = "HIDDEN-TRAILING-PAYLOAD!".encodeToByteArray(),
            )
        assertFalse(
            "mAB tag with >3 trailing unvalidated bytes must be rejected",
            isValidIccProfileBytes(trailingLutProfile),
        )

        val overlappingTags = overlappingTagIccProfile()
        assertFalse(
            "overlapping non-identical ICC tag ranges must be rejected",
            isValidIccProfileBytes(overlappingTags),
        )
    }

    private fun overlappingTagIccProfile(): ByteArray {
        val wtptData =
            "XYZ \u0000\u0000\u0000\u0000".encodeToByteArray() +
                u32be(0x0000f6d6) +
                u32be(0x00010000) +
                u32be(0x0000d32d)
        val kTrcData = "curv\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000".encodeToByteArray()
        val tagCount = 3
        val tableEnd = 128 + 4 + tagCount * 12
        val wtptOffset = tableEnd
        val kTrcOffset = wtptOffset + wtptData.size
        // Overlapping tag starts at wtptOffset with shorter size (12 < 20), which is NOT an identical alias.
        val table =
            "wtpt".encodeToByteArray() + u32be(wtptOffset) + u32be(wtptData.size) +
                "desc".encodeToByteArray() + u32be(wtptOffset) + u32be(12) +
                "kTRC".encodeToByteArray() + u32be(kTrcOffset) + u32be(kTrcData.size)
        val totalSize = kTrcOffset + kTrcData.size
        val header = ByteArray(128)
        u32be(totalSize).copyInto(header, 0)
        header[8] = 4
        "mntr".encodeToByteArray().copyInto(header, 12)
        "GRAY".encodeToByteArray().copyInto(header, 16)
        "XYZ ".encodeToByteArray().copyInto(header, 20)
        "acsp".encodeToByteArray().copyInto(header, 36)
        return header + u32be(tagCount) + table + wtptData + kTrcData
    }

    private fun cmykLutAbProfile(
        canary: String,
        includeA2BClut: Boolean,
        includeB2AClut: Boolean,
        extraA2bTrailingBytes: ByteArray = ByteArray(0),
    ): ByteArray {
        val wtptData =
            "XYZ \u0000\u0000\u0000\u0000".encodeToByteArray() +
                u32be(0x0000f6d6) +
                u32be(0x00010000) +
                u32be(0x0000d32d)
        val a2b0Data =
            lutAbTag(type = "mAB ", inCh = 4, outCh = 3, bCount = 3, includeClut = includeA2BClut) +
                extraA2bTrailingBytes
        val b2a0Data = lutAbTag(type = "mBA ", inCh = 3, outCh = 4, bCount = 3, includeClut = includeB2AClut)
        val rawDesc = "text\u0000\u0000\u0000\u0000".encodeToByteArray() + canary.encodeToByteArray()
        val descPad = (4 - (rawDesc.size and 3)) and 3
        val descData = rawDesc + ByteArray(descPad)
        val tagEntries =
            listOf(
                Triple("wtpt", wtptData, wtptData.size),
                Triple("A2B0", a2b0Data, a2b0Data.size),
                Triple("B2A0", b2a0Data, b2a0Data.size),
                Triple("desc", descData, rawDesc.size),
            )
        var cursor = 128 + 4 + tagEntries.size * 12
        val table = ByteArray(tagEntries.size * 12)
        tagEntries.forEachIndexed { index, (sig, padded, rawSize) ->
            val base = index * 12
            sig.encodeToByteArray().copyInto(table, base)
            u32be(cursor).copyInto(table, base + 4)
            u32be(rawSize).copyInto(table, base + 8)
            cursor += padded.size
        }
        val header = ByteArray(128)
        u32be(cursor).copyInto(header, 0)
        header[8] = 4
        "prtr".encodeToByteArray().copyInto(header, 12)
        "CMYK".encodeToByteArray().copyInto(header, 16)
        "XYZ ".encodeToByteArray().copyInto(header, 20)
        "acsp".encodeToByteArray().copyInto(header, 36)
        return header + u32be(tagEntries.size) + table + wtptData + a2b0Data + b2a0Data + descData
    }

    private fun lutAbTag(
        type: String,
        inCh: Int,
        outCh: Int,
        bCount: Int,
        includeClut: Boolean,
    ): ByteArray {
        val identityCurve = "curv\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000".encodeToByteArray()
        val bCurves = ByteArray(bCount * identityCurve.size)
        repeat(bCount) { idx -> identityCurve.copyInto(bCurves, idx * identityCurve.size) }
        val bOff = 32
        val clutOff = if (includeClut) bOff + bCurves.size else 0
        val clut =
            if (includeClut) {
                val grid = ByteArray(20)
                repeat(inCh) { dim -> grid[dim] = 2 }
                grid[16] = 1
                grid + ByteArray((1 shl inCh) * outCh)
            } else {
                ByteArray(0)
            }
        val header =
            type.encodeToByteArray() +
                ByteArray(4) +
                byteArrayOf(inCh.toByte(), outCh.toByte(), 0, 0) +
                u32be(bOff) +
                u32be(0) +
                u32be(0) +
                u32be(clutOff) +
                u32be(0)
        return header + bCurves + clut
    }

    private fun minimalJpegWithApp2(app2Payload: ByteArray): ByteArray =
        byteArrayOf(0xff.toByte(), 0xd8.toByte()) +
            jpegSegment(0xe2, app2Payload) +
            jpegSegment(0xdb, byteArrayOf(0, 1, 2, 3)) +
            jpegSegment(0xc0, byteArrayOf(8, 0, 1, 0, 1, 1, 1, 0x11, 0)) +
            jpegSegment(0xda, byteArrayOf(1, 1, 0, 0, 0x3f, 0)) +
            byteArrayOf(0x12, 0x34, 0xff.toByte(), 0xd9.toByte())

    private fun jpegSegment(
        marker: Int,
        payload: ByteArray,
    ): ByteArray {
        val len = payload.size + 2
        return byteArrayOf(0xff.toByte(), marker.toByte(), (len ushr 8).toByte(), len.toByte()) + payload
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

    private fun u32be(value: Int): ByteArray =
        byteArrayOf(
            (value ushr 24).toByte(),
            (value ushr 16).toByte(),
            (value ushr 8).toByte(),
            value.toByte(),
        )
}
