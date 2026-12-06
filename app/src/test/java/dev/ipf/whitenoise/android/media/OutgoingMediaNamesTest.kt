package dev.ipf.whitenoise.android.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OutgoingMediaNamesTest {
    @Test
    fun neutralImageNamesAreRandomAndCarryTheTypesExtension() {
        val names = List(8) { OutgoingMediaNames.defaultImageFileName("image/png") }
        assertTrue(names.all { Regex("capture_\\d+\\.png").matches(it) })
        assertEquals(names.size, names.toSet().size)
        assertTrue(OutgoingMediaNames.defaultImageFileName("image/jpeg").endsWith(".jpg"))
        assertTrue(OutgoingMediaNames.defaultImageFileName("image/webp").endsWith(".webp"))
        assertTrue(OutgoingMediaNames.defaultImageFileName("image/gif").endsWith(".gif"))
    }

    @Test
    fun neutralVideoNamesFollowTheVideoType() {
        assertTrue(Regex("capture_\\d+\\.mp4").matches(OutgoingMediaNames.defaultVideoFileName("video/mp4")))
        assertTrue(OutgoingMediaNames.defaultVideoFileName("video/quicktime").endsWith(".mov"))
        assertTrue(OutgoingMediaNames.defaultVideoFileName("video/webm").endsWith(".webm"))
        assertTrue(OutgoingMediaNames.defaultVideoFileName("video/x-unknown").endsWith(".mp4"))
    }

    @Test
    fun documentSniffRecognizesHeicAvifAndTiffStills() {
        fun ftyp(brand: String) =
            byteArrayOf(0, 0, 0, 24) + "ftyp$brand".encodeToByteArray() + ByteArray(4) +
                "$brand$brand".encodeToByteArray()
        val tiffLittle = byteArrayOf(0x49, 0x49, 0x2A, 0, 8, 0, 0, 0)
        val tiffBig = byteArrayOf(0x4D, 0x4D, 0, 0x2A, 0, 0, 0, 8)
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        assertEquals("image/heif", DocumentImageSniff.mediaType(ftyp("heic")))
        assertEquals("image/heif", DocumentImageSniff.mediaType(ftyp("avif")))
        assertEquals("image/tiff", DocumentImageSniff.mediaType(tiffLittle))
        assertEquals("image/tiff", DocumentImageSniff.mediaType(tiffBig))
        assertEquals("image/png", DocumentImageSniff.mediaType(png))
        assertEquals(null, DocumentImageSniff.mediaType(ftyp("isom")))
        assertEquals(null, DocumentImageSniff.mediaType("%PDF-1.4".encodeToByteArray()))
    }
}
