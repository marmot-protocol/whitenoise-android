package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.media.isDocumentImageContent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentImagePolicyTest {
    /** A still-image compatible brand routes a generic ISO container into image preparation. */
    @Test
    fun compatibleIsoImageBrandIsRecognized() {
        val prefix = isoBrand("avif")
        assertTrue(isDocumentImageContent(prefix))
    }

    /** A video-branded MP4 still reaches the separate video scrubber. */
    @Test
    fun videoBrandDoesNotUseImagePreparation() {
        val prefix = isoBrand("mp42")
        assertFalse(isDocumentImageContent(prefix))
    }

    /** Ordinary PDFs are still sent through document preparation. */
    @Test
    fun nonImageDocumentKeepsRawFilePath() {
        assertFalse(isDocumentImageContent("%PDF-1.7".encodeToByteArray()))
    }

    /** A complete ftyp box with one compatible [brand] and a generic major brand. */
    private fun isoBrand(brand: String): ByteArray {
        val header = byteArrayOf(0, 0, 0, 20) + "ftypisom".encodeToByteArray()
        return header + ByteArray(4) + brand.encodeToByteArray()
    }
}
