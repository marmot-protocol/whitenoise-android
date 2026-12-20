package dev.ipf.whitenoise.android.media

import dev.ipf.whitenoise.android.state.DraftStoredFile
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.withSafeUploadFileName
import dev.ipf.whitenoise.android.ui.conversation.media.safeDocumentDisplayName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for UTF-8 byte-ceiling, strict surrogate sanitization, and legacy filename clamping (#5640). */
class MediaDisplayNameTest {
    /** Multi-byte filenames obey MDK V2's 255 UTF-8 byte ceiling without splitting code points or extensions. */
    @Test
    fun safeDisplayNameEnforcesUtf8ByteCeilingAndCodePointBoundaries() {
        val cjkPdf = MediaPipeline.safeDisplayName("報".repeat(100) + ".pdf", "file")
        assertStrictUtf8WithinLimits(cjkPdf)
        assertEquals("報".repeat(83) + ".pdf", cjkPdf)

        val exactCeiling = "報".repeat(85)
        assertEquals(255, exactCeiling.encodeToByteArray(throwOnInvalidSequence = true).size)
        assertEquals(exactCeiling, MediaPipeline.safeDisplayName(exactCeiling, "file"))
        assertEquals(exactCeiling, MediaPipeline.safeDisplayName("報".repeat(86), "file"))

        val emojiPng = MediaPipeline.safeDisplayName("😀".repeat(90) + ".png", "file")
        assertStrictUtf8WithinLimits(emojiPng)
        assertTrue(emojiPng.endsWith(".png"))
        assertFalse(Character.isHighSurrogate(emojiPng[emojiPng.length - 5]))

        val oddSurrogate = MediaPipeline.safeDisplayName("a" + "😀".repeat(70), "file")
        assertStrictUtf8WithinLimits(oddSurrogate)
        assertFalse(Character.isHighSurrogate(oddSurrogate.last()))

        val shortMultiByteExt = MediaPipeline.safeDisplayName("報".repeat(80) + "." + "文".repeat(10), "file")
        assertStrictUtf8WithinLimits(shortMultiByteExt)
        assertTrue(shortMultiByteExt.endsWith("." + "文".repeat(10)))

        val longMultiByteExt = MediaPipeline.safeDisplayName("a".repeat(100) + "." + "報".repeat(30), "file")
        assertStrictUtf8WithinLimits(longMultiByteExt)
        assertTrue(longMultiByteExt.endsWith("." + "報".repeat(24)))

        val dotAndSpaces = MediaPipeline.safeDisplayName("." + " ".repeat(120) + "a", "file")
        assertEquals("file", dotAndSpaces)
    }

    /** Isolated high and low surrogates are stripped so strict UniFFI UTF-8 encoding never fails. */
    @Test
    fun unpairedSurrogatesAreRemovedForStrictUtf8Encoding() {
        assertEquals("a.pdf", MediaPipeline.safeDisplayName("a\uD800.pdf", "file"))
        assertEquals("a.pdf", MediaPipeline.safeDisplayName("a\uDC00.pdf", "file"))
        assertEquals(".pdf", MediaPipeline.safeDisplayName("\uDC00\uD800.pdf", "file"))
        assertEquals("\uD800\uDC00.pdf", MediaPipeline.safeDisplayName("\uD800\uD800\uDC00.pdf", "file"))
        assertEquals("file", MediaPipeline.safeDisplayName("\uD800".repeat(100), "file"))
        assertEquals("file", MediaPipeline.safeDisplayName("\uDC00".repeat(100), "\uD800"))
        listOf("a\uD800.pdf", "a\uDC00.pdf", "\uDC00\uD800.pdf", "\uD800".repeat(100)).forEach { raw ->
            assertStrictUtf8WithinLimits(MediaPipeline.safeDisplayName(raw, "file"))
        }
    }

    /** Document display names, recompressed JPEGs, and legacy restored attachments enforce the 255-byte ceiling. */
    @Test
    fun documentRecompressedJpegAndRestoredDraftNamesEnforceUtf8Ceiling() {
        val overlong = "報".repeat(100) + ".pdf"
        val docName = safeDocumentDisplayName(overlong)
        assertEquals("報".repeat(83) + ".pdf", docName)
        assertStrictUtf8WithinLimits(docName)

        val recompressedCjk = OutgoingMediaNames.safeRecompressedJpegFileName("報".repeat(100))
        assertStrictUtf8WithinLimits(recompressedCjk)
        assertTrue(recompressedCjk.endsWith(".jpg"))

        val legacyRestored =
            PendingAttachment(byteArrayOf(1, 2, 3), "application/pdf", overlong, nativeDraftAttachmentId = "document-1")
        val normalized = legacyRestored.withSafeUploadFileName()
        assertEquals("報".repeat(83) + ".pdf", normalized.fileName)
        assertEquals(overlong, normalized.nativeDraftFileName)
        assertStrictUtf8WithinLimits(normalized.fileName)

        val alreadySafe = PendingAttachment(byteArrayOf(1, 2, 3), "application/pdf", "ok.pdf")
        assertSame(alreadySafe, alreadySafe.withSafeUploadFileName())
        assertNull(alreadySafe.withSafeUploadFileName().nativeDraftFileName)

        val storedFile =
            PendingAttachment(
                ByteArray(0),
                "application/pdf",
                overlong,
                draftFile = DraftStoredFile("document-2", 42L),
                nativeDraftAttachmentId = "document-2",
            )
        assertSame(storedFile, storedFile.withSafeUploadFileName())
    }

    /** Verifies strict UTF-8 encoding (matching UniFFI CodingErrorAction.REPORT) plus char and byte ceilings. */
    private fun assertStrictUtf8WithinLimits(name: String) {
        assertTrue("filename must not be blank", name.isNotBlank())
        assertFalse("filename must not contain NUL", '\u0000' in name)
        assertTrue("UTF-16 ceiling exceeded: ${name.length}", name.length <= 120)
        val encoded = name.encodeToByteArray(throwOnInvalidSequence = true)
        assertTrue("MDK V2 255 UTF-8 byte ceiling exceeded: ${encoded.size}", encoded.size <= 255)
    }
}
