package dev.ipf.whitenoise.android.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.state.PendingAttachment
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Random

/** One generated JPEG whose size lives inside its real image scan data, along with its pixel dimensions. */
internal class GeneratedJpeg(
    val bytes: ByteArray,
    val dimensions: String,
)

/** Generated, decodable media for genuine sends. Nothing here reads a user file or personal account. */
internal object FixtureMediaAssets {
    private const val BLOCK_PIXELS = 32
    private const val JPEG_QUALITY = 85
    private const val LARGE_JPEG_QUALITY = 98
    private const val LARGE_JPEG_MAX_QUALITY = 100
    private const val SANITIZER_HEADROOM_BYTES = 64 * 1024
    private const val OPAQUE_ALPHA_MASK = -0x1000000
    private const val XORSHIFT_FALLBACK_SEED = 0x6D2B79F5
    private const val XORSHIFT_SHIFT_A = 13
    private const val XORSHIFT_SHIFT_B = 17
    private const val XORSHIFT_SHIFT_C = 5
    private const val HIGH_BITS_SHIFT = 32
    private const val FREE_BOX_HEADER_BYTES = 8
    private const val CHANNEL_RANGE = 256
    private const val VIDEO_ASSET = "silent-black-10s.mp4.b64"
    private val LARGE_JPEG_CANDIDATES =
        listOf(
            Triple(1600, 1200, LARGE_JPEG_QUALITY),
            Triple(2048, 1536, LARGE_JPEG_QUALITY),
            Triple(2560, 1920, LARGE_JPEG_MAX_QUALITY),
        )

    /** A real JPEG whose noisy blocks keep it large enough to be a meaningful image rather than a trivial constant. */
    fun jpeg(
        seed: Long,
        width: Int = 1280,
        height: Int = 960,
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val random = Random(seed)
        val paint = Paint()
        for (y in 0 until height step BLOCK_PIXELS) {
            for (x in 0 until width step BLOCK_PIXELS) {
                val red = random.nextInt(CHANNEL_RANGE)
                val green = random.nextInt(CHANNEL_RANGE)
                paint.color = Color.rgb(red, green, random.nextInt(CHANNEL_RANGE))
                canvas.drawRect(
                    x.toFloat(),
                    y.toFloat(),
                    (x + BLOCK_PIXELS).toFloat(),
                    (y + BLOCK_PIXELS).toFloat(),
                    paint,
                )
            }
        }
        return ByteArrayOutputStream().use { output ->
            val encoded = bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
            check(encoded) { "generated JPEG was not encoded" }
            bitmap.recycle()
            output.toByteArray()
        }
    }

    /** The bundled benign 10 second H.264/AAC clip, decoded from the instrumentation package's own assets. */
    fun video(): ByteArray {
        val encoded =
            InstrumentationRegistry
                .getInstrumentation()
                .context.assets
                .open(VIDEO_ASSET)
                .use { it.readBytes() }
        return Base64.decode(encoded, Base64.DEFAULT)
    }

    /**
     * Grows a valid MP4 to [targetBytes] with a top-level `free` box, which every ISO BMFF reader skips, so the result
     * still decodes and plays. It tests size thresholds only and is not representative throughput evidence.
     */
    fun paddedVideo(
        base: ByteArray,
        targetBytes: Int,
        seed: Long,
    ): ByteArray {
        require(targetBytes > base.size + FREE_BOX_HEADER_BYTES)
        val padding = targetBytes - base.size
        val box = ByteBuffer.allocate(padding)
        box.putInt(padding)
        box.put("free".toByteArray(Charsets.US_ASCII))
        val filler = ByteArray(padding - FREE_BOX_HEADER_BYTES)
        Random(seed).nextBytes(filler)
        box.put(filler)
        return base + box.array()
    }

    /**
     * Encodes a valid JPEG whose entropy-coded scan data alone exceeds [targetBytes] bytes, with no trailing post-EOI
     * bytes or container metadata, so outbound image sanitization preserves its size on upload. It exists to make an
     * image large enough to observe a transfer, not to measure throughput.
     */
    fun largeJpeg(
        targetBytes: Int,
        seed: Long,
    ): GeneratedJpeg {
        require(targetBytes > 0)
        val minimumBytes = targetBytes + SANITIZER_HEADROOM_BYTES
        for ((width, height, quality) in LARGE_JPEG_CANDIDATES) {
            val encoded = encodeNoisyJpeg(width, height, quality, seed)
            if (encoded.size >= minimumBytes) {
                return GeneratedJpeg(encoded, "${width}x$height")
            }
        }
        error("generated JPEG did not reach $minimumBytes bytes")
    }

    private fun encodeNoisyJpeg(
        width: Int,
        height: Int,
        quality: Int,
        seed: Long,
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val row = IntArray(width)
        val initialSeed = seed.toInt() xor (seed ushr HIGH_BITS_SHIFT).toInt()
        var state = if (initialSeed == 0) XORSHIFT_FALLBACK_SEED else initialSeed
        try {
            for (y in 0 until height) {
                for (x in 0 until width) {
                    state = state xor (state shl XORSHIFT_SHIFT_A)
                    state = state xor (state ushr XORSHIFT_SHIFT_B)
                    state = state xor (state shl XORSHIFT_SHIFT_C)
                    row[x] = state or OPAQUE_ALPHA_MASK
                }
                bitmap.setPixels(row, 0, width, 0, y, width, 1)
            }
            return ByteArrayOutputStream().use { output ->
                val encoded = bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output)
                check(encoded) { "generated JPEG was not encoded" }
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    /** One generated attachment as the shipping send path accepts it, with the digest the readback must reproduce. */
    fun attachment(
        bytes: ByteArray,
        mediaType: String,
        fileName: String,
        dim: String? = null,
    ) = PendingAttachment(bytes, mediaType, fileName, dim)
}
