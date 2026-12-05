package dev.ipf.whitenoise.android.state

import android.graphics.Bitmap
import android.graphics.Color
import androidx.exifinterface.media.ExifInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

/** Text planted in XMP and PNG text chunks; it must never reach a stored or uploaded emoji. */
internal const val PRIVATE_XMP_MARKER = "PRIVATE-XMP-MARKER"

private const val XMP_NAMESPACE = "http://ns.adobe.com/xap/1.0\u0000"
private const val PNG_SIGNATURE_AND_IHDR_LENGTH = 33

internal fun emojiBitmapBytes(format: Bitmap.CompressFormat): ByteArray {
    val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
    return ByteArrayOutputStream().also { bitmap.compress(format, 100, it) }.toByteArray()
}

/** [ByteArray] contains [PRIVATE_XMP_MARKER] as raw bytes. */
internal fun ByteArray.carriesXmpMarker(): Boolean = String(this, Charsets.ISO_8859_1).contains(PRIVATE_XMP_MARKER)

/** A JPEG with EXIF GPS and device tags plus an XMP APP1 segment, each checked to be present. */
internal fun jpegWithPrivateMetadata(folder: TemporaryFolder): ByteArray {
    val file = folder.newFile()
    file.writeBytes(emojiBitmapBytes(Bitmap.CompressFormat.JPEG))
    ExifInterface(file.absolutePath).apply {
        setAttribute(ExifInterface.TAG_MAKE, "Private device")
        setAttribute(ExifInterface.TAG_MODEL, "Private model")
        setLatLong(48.8584, 2.2945)
        saveAttributes()
    }
    val exifBytes = file.readBytes()
    val source = ExifInterface(exifBytes.inputStream())
    assertEquals("Private device", source.getAttribute(ExifInterface.TAG_MAKE))
    assertTrue(source.latLong != null)
    val payload = (XMP_NAMESPACE + "<x:xmpmeta>$PRIVATE_XMP_MARKER</x:xmpmeta>").toByteArray(Charsets.ISO_8859_1)
    val segmentLength = payload.size + 2
    val withXmp =
        ByteArrayOutputStream().apply {
            write(exifBytes, 0, 2)
            write(byteArrayOf(0xff.toByte(), 0xe1.toByte(), (segmentLength shr 8).toByte(), segmentLength.toByte()))
            write(payload)
            write(exifBytes, 2, exifBytes.size - 2)
        }.toByteArray()
    assertTrue(withXmp.carriesXmpMarker())
    return withXmp
}

/** A PNG with an XMP iTXt chunk, a tEXt chunk and an eXIf chunk right after its header. */
internal fun pngWithPrivateMetadata(): ByteArray {
    val png = emojiBitmapBytes(Bitmap.CompressFormat.PNG)
    val itxt = ("XML:com.adobe.xmp\u0000\u0000\u0000\u0000\u0000<x:xmpmeta>$PRIVATE_XMP_MARKER</x:xmpmeta>")
    val chunks =
        pngChunk("iTXt", itxt.toByteArray(Charsets.ISO_8859_1)) +
            pngChunk("tEXt", "Comment\u0000$PRIVATE_XMP_MARKER".toByteArray(Charsets.ISO_8859_1)) +
            pngChunk("eXIf", "MM\u0000*\u0000\u0000\u0000\u0008$PRIVATE_XMP_MARKER".toByteArray(Charsets.ISO_8859_1))
    val withMetadata =
        png.copyOfRange(0, PNG_SIGNATURE_AND_IHDR_LENGTH) + chunks +
            png.copyOfRange(PNG_SIGNATURE_AND_IHDR_LENGTH, png.size)
    assertTrue(withMetadata.carriesXmpMarker())
    return withMetadata
}

private fun pngChunk(
    type: String,
    data: ByteArray,
): ByteArray {
    val typeAndData = type.toByteArray(Charsets.ISO_8859_1) + data
    val crc = CRC32().apply { update(typeAndData) }.value
    return ByteArrayOutputStream().apply {
        write(u32(data.size.toLong()))
        write(typeAndData)
        write(u32(crc))
    }.toByteArray()
}

private fun u32(value: Long): ByteArray = ByteArray(4) { (value shr (24 - 8 * it)).toByte() }

/** No EXIF GPS, device tags or planted XMP and text remain in [bytes]. */
internal fun assertNoPrivateMetadata(bytes: ByteArray) {
    assertTrue("metadata marker survived", !bytes.carriesXmpMarker())
    assertTrue("XMP packet survived", !String(bytes, Charsets.ISO_8859_1).contains("ns.adobe.com/xap"))
    val metadata = ExifInterface(bytes.inputStream())
    assertNull(metadata.latLong)
    assertNull(metadata.getAttribute(ExifInterface.TAG_MAKE))
    assertNull(metadata.getAttribute(ExifInterface.TAG_MODEL))
    assertNull(metadata.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
}
