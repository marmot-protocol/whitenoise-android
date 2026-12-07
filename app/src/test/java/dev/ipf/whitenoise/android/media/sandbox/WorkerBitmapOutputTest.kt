package dev.ipf.whitenoise.android.media.sandbox

import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater

/** A 16-bit PNG decodes wider than `ARGB_8888`; the worker still returns pixels the host accepts (#4891). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class)
class WorkerBitmapOutputTest {
    @Test
    fun sixteenBitPngDecodesToAnOutputTheHostAccepts() {
        val decoded = requireNotNull(PlatformMediaDecoder.decode(png16(WIDTH, HEIGHT), EDGE, false))
        assertEquals(Bitmap.Config.RGBA_F16, decoded.config)
        assertFalse(WorkerBitmapOutput.accepts(decoded))

        val output = requireNotNull(WorkerBitmapOutput.normalize(decoded))

        assertTrue(decoded.isRecycled)
        assertTrue(WorkerBitmapOutput.accepts(output))
        assertEquals(WIDTH, output.width)
        assertEquals(HEIGHT, output.height)
        assertFalse(output.hasAlpha())
        val pixel = output.getPixel(WIDTH / 2, HEIGHT / 2)
        assertEquals(255, Color.red(pixel))
        assertTrue(Color.green(pixel) in 126..130)
        assertEquals(0, Color.blue(pixel))
        val capacity = requireNotNull(MediaDecodePolicy.outputCapacity(EDGE))
        assertNotNull(MediaDecodePolicy.pixelBytes(output.width, output.height, EDGE, capacity))
        output.recycle()
    }

    @Test
    fun convertedOutputStillMeetsTheWorkerOutputCap() {
        val decoded = requireNotNull(PlatformMediaDecoder.decode(png16(WIDTH, HEIGHT), EDGE, false))
        val output = requireNotNull(WorkerBitmapOutput.normalize(decoded))
        val smallEdge = WIDTH - 1
        assertNull(MediaDecodePolicy.pixelBytes(output.width, output.height, smallEdge, Int.MAX_VALUE))
        assertNull(MediaDecodePolicy.pixelBytes(output.width, output.height, EDGE, output.width * output.height))
        output.recycle()
    }

    @Test
    fun sixteenBitRegionDecodesToAnOutputTheHostAccepts() {
        val decoded =
            requireNotNull(
                PlatformMediaDecoder.region(png16(WIDTH, HEIGHT), MediaImageRegion(0, 0, WIDTH, HEIGHT / 2), EDGE),
            )
        assertEquals(Bitmap.Config.RGBA_F16, decoded.config)
        assertFalse(WorkerBitmapOutput.accepts(decoded))
        val output = requireNotNull(WorkerBitmapOutput.normalize(decoded))
        assertTrue(WorkerBitmapOutput.accepts(output))
        assertEquals(WIDTH, output.width)
        assertEquals(HEIGHT / 2, output.height)
        output.recycle()
    }

    @Test
    fun narrowerCodecOutputIsAlsoConverted() {
        val source = Bitmap.createBitmap(4, 3, Bitmap.Config.RGB_565)
        source.eraseColor(Color.BLUE)
        val output = requireNotNull(WorkerBitmapOutput.normalize(source))
        assertTrue(source.isRecycled)
        assertTrue(WorkerBitmapOutput.accepts(output))
        assertEquals(Color.BLUE, output.getPixel(1, 1))
        output.recycle()
    }

    @Test
    fun anAcceptedBitmapPassesThroughUnchanged() {
        val bitmap = Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888)
        assertSame(bitmap, WorkerBitmapOutput.normalize(bitmap))
        assertFalse(bitmap.isRecycled)
        bitmap.recycle()
    }

    @Test
    fun widerCodecOutputSamplesFurtherWithinTheSameByteBudget() {
        val region = MediaImageRegion(0, 0, 4096, 4096)
        assertEquals(1, MediaDecodePolicy.regionSampleSize(region, 4096))
        assertEquals(2, MediaDecodePolicy.regionSampleSize(region, 4096, Long.SIZE_BYTES))
        assertNull(MediaDecodePolicy.regionSampleSize(MediaImageRegion(0, 0, 7200, 5400), 4096, Long.SIZE_BYTES))
        assertEquals(Long.SIZE_BYTES, WorkerBitmapOutput.decodedBytesPerPixel(Bitmap.Config.RGBA_F16))
        assertEquals(Int.SIZE_BYTES, WorkerBitmapOutput.decodedBytesPerPixel(Bitmap.Config.ARGB_8888))
    }

    private companion object {
        const val WIDTH = 90
        const val HEIGHT = 70
        const val EDGE = 128

        /** An opaque RGB PNG with 16 bits per channel, filled with (0xFFFF, 0x8080, 0x0000), as in the report. */
        fun png16(
            width: Int,
            height: Int,
        ): ByteArray {
            val rows = ByteArrayOutputStream()
            repeat(height) {
                rows.write(0)
                repeat(width) { rows.write(byteArrayOf(-1, -1, 0x80.toByte(), 0x80.toByte(), 0, 0)) }
            }
            val deflater = Deflater()
            deflater.setInput(rows.toByteArray())
            deflater.finish()
            val compressed = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (!deflater.finished()) compressed.write(buffer, 0, deflater.deflate(buffer))
            deflater.end()
            val png = ByteArrayOutputStream()
            png.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            val header = ByteArrayOutputStream()
            DataOutputStream(header).apply {
                writeInt(width)
                writeInt(height)
                writeByte(16)
                writeByte(2)
                writeByte(0)
                writeByte(0)
                writeByte(0)
            }
            chunk(png, "IHDR", header.toByteArray())
            chunk(png, "IDAT", compressed.toByteArray())
            chunk(png, "IEND", ByteArray(0))
            return png.toByteArray()
        }

        fun chunk(
            out: ByteArrayOutputStream,
            type: String,
            data: ByteArray,
        ) {
            val stream = DataOutputStream(out)
            val typeBytes = type.toByteArray(Charsets.US_ASCII)
            stream.writeInt(data.size)
            stream.write(typeBytes)
            stream.write(data)
            val crc = CRC32()
            crc.update(typeBytes)
            crc.update(data)
            stream.writeInt(crc.value.toInt())
        }
    }
}
