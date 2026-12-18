package dev.ipf.whitenoise.android.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaImageRegion
import dev.ipf.whitenoise.android.ui.conversation.media.DecodedAttachmentPresentation
import dev.ipf.whitenoise.android.ui.conversation.media.decodeMessageAttachmentImage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater

/** A 16-bit PNG, which Android decodes to `RGBA_F16`, renders through the real isolated worker (#4891). */
@RunWith(AndroidJUnit4::class)
@PullRequestDeviceSmoke
class HighBitDepthImageDeviceTest {
    @Before
    fun installDecoder() {
        IsolatedMediaDecoder.install(InstrumentationRegistry.getInstrumentation().targetContext)
    }

    /** Verifies 16-bit PNGs decode into a HARDWARE display bubble and software viewer region with intact pixels. */
    @Test
    fun sixteenBitPngRendersInTheBubbleAndTheViewer() {
        val bytes = png16()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        assertEquals(Bitmap.Config.RGBA_F16, bounds.outConfig)

        val bubble =
            runBlocking { decodeMessageAttachmentImage(bytes, "image/png", MediaPipeline.THUMBNAIL_MAX_EDGE_PX) }
        check(bubble is DecodedAttachmentPresentation.Static) { "16-bit PNG did not decode: $bubble" }
        val region = IsolatedMediaDecoder.region(bytes, MediaImageRegion(0, 0, WIDTH, HEIGHT / 2), WIDTH)
        checkNotNull(region) { "16-bit PNG region did not decode" }
        try {
            assertEquals(WIDTH, bubble.bitmap.width)
            assertEquals(HEIGHT, bubble.bitmap.height)
            assertEquals(Bitmap.Config.HARDWARE, bubble.bitmap.config)
            val bubblePixel =
                requireNotNull(
                    DisplayBitmaps.withSoftwareCopy(bubble.bitmap) { it.getPixel(WIDTH / 2, HEIGHT / 2) },
                )
            assertOrange(bubblePixel)
            assertEquals(WIDTH, region.width)
            assertEquals(HEIGHT / 2, region.height)
            assertOrange(region.getPixel(WIDTH / 2, HEIGHT / 4))
        } finally {
            bubble.bitmap.recycle()
            region.recycle()
        }
    }

    private fun assertOrange(pixel: Int) {
        assertEquals(255, Color.red(pixel))
        assertTrue("green ${Color.green(pixel)}", Color.green(pixel) in 126..130)
        assertEquals(0, Color.blue(pixel))
    }

    private companion object {
        const val WIDTH = 180
        const val HEIGHT = 140

        /** An opaque RGB PNG with 16 bits per channel, filled with (0xFFFF, 0x8080, 0x0000). */
        fun png16(): ByteArray {
            val rows = ByteArrayOutputStream()
            repeat(HEIGHT) {
                rows.write(0)
                repeat(WIDTH) { rows.write(byteArrayOf(-1, -1, 0x80.toByte(), 0x80.toByte(), 0, 0)) }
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
                writeInt(WIDTH)
                writeInt(HEIGHT)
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
