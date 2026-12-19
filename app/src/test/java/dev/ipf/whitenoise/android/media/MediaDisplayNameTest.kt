package dev.ipf.whitenoise.android.media

import dev.ipf.whitenoise.android.ui.conversation.media.safeDocumentDisplayName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for UTF-8 byte-ceiling and code-point-safe filename clamping (#5640). */
class MediaDisplayNameTest {
    /** Multi-byte filenames obey MDK V2's 255 UTF-8 byte ceiling without splitting code points or extensions. */
    @Test
    fun safeDisplayNameEnforcesUtf8ByteCeilingAndCodePointBoundaries() {
        val cjkPdf = MediaPipeline.safeDisplayName("報".repeat(100) + ".pdf", "file")
        val cjkBytes = cjkPdf.encodeToByteArray().size
        assertTrue("UTF-8 bytes must fit MDK V2 ceiling: $cjkBytes", cjkBytes <= 255)
        assertTrue(cjkPdf.length <= 120)
        assertTrue(cjkPdf.endsWith(".pdf"))
        assertEquals("報".repeat(83) + ".pdf", cjkPdf)

        val exactCeiling = "報".repeat(85)
        assertEquals(255, exactCeiling.encodeToByteArray().size)
        assertEquals(exactCeiling, MediaPipeline.safeDisplayName(exactCeiling, "file"))
        assertEquals(exactCeiling, MediaPipeline.safeDisplayName("報".repeat(86), "file"))

        val emojiPng = MediaPipeline.safeDisplayName("😀".repeat(90) + ".png", "file")
        assertTrue(emojiPng.encodeToByteArray().size <= 255)
        assertTrue(emojiPng.length <= 120)
        assertTrue(emojiPng.endsWith(".png"))
        assertFalse(Character.isHighSurrogate(emojiPng[emojiPng.length - 5]))

        val oddSurrogate = MediaPipeline.safeDisplayName("a" + "😀".repeat(70), "file")
        assertTrue(oddSurrogate.encodeToByteArray().size <= 255)
        assertTrue(oddSurrogate.length <= 120)
        assertFalse(Character.isHighSurrogate(oddSurrogate.last()))

        val longMultiByteExt = MediaPipeline.safeDisplayName("a".repeat(100) + "." + "報".repeat(30), "file")
        assertTrue(longMultiByteExt.encodeToByteArray().size <= 255)
        assertTrue(longMultiByteExt.length <= 120)
        assertTrue('.' in longMultiByteExt)

        val loneSurrogates = MediaPipeline.safeDisplayName("\uD800".repeat(100), "file")
        assertTrue(loneSurrogates.encodeToByteArray().size <= 255)
        assertTrue(loneSurrogates.toByteArray(Charsets.UTF_8).size <= 255)

        val dotAndSpaces = MediaPipeline.safeDisplayName("." + " ".repeat(120) + "a", "file")
        assertEquals("file", dotAndSpaces)
    }

    /** Document display names and recompressed JPEG filenames stay within MDK V2's 255 UTF-8 byte ceiling. */
    @Test
    fun documentAndRecompressedJpegNamesEnforceUtf8ByteCeiling() {
        val docName = safeDocumentDisplayName("報".repeat(100) + ".pdf")
        assertEquals("報".repeat(83) + ".pdf", docName)
        assertTrue(docName.encodeToByteArray().size <= 255)

        val recompressedCjk = OutgoingMediaNames.safeRecompressedJpegFileName("報".repeat(100))
        assertTrue(recompressedCjk.encodeToByteArray().size <= 255)
        assertTrue(recompressedCjk.length <= 120)
        assertTrue(recompressedCjk.endsWith(".jpg"))
    }
}
