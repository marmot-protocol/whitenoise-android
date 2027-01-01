package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.os.SystemClock
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.decodeOwnedMedia
import dev.ipf.whitenoise.android.media.displayThumbnailEncodingFormat
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeReply
import dev.ipf.whitenoise.android.media.sandbox.MediaRefusalLedger
import dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/** The largest encoded picture the reader decodes, embedded or linked. */
internal const val HTML_PICTURE_MAX_BYTES = 8 * 1024 * 1024

/**
 * A picture this app drew and encoded itself. It is made only from decoded pixels, so nothing the sender wrote can
 * reach the browser through one.
 */
internal class ReencodedPicture private constructor(
    val mimeType: String,
    val bytes: ByteArray,
) {
    companion object {
        private const val QUALITY = 88

        /**
         * Encodes [pixels] as JPEG, or as lossless WebP when any of them is see-through. The encoder stops at [limit]
         * bytes, which gives null.
         */
        fun of(
            pixels: Bitmap,
            limit: Int,
        ): ReencodedPicture? {
            val format = displayThumbnailEncodingFormat(pixels)
            val bytes =
                LimitedOutput(limit).use { output ->
                    val complete = pixels.compress(format, QUALITY, output) && !output.stopped
                    if (complete) output.toByteArray() else null
                } ?: return null
            val mimeType = if (format == Bitmap.CompressFormat.JPEG) "image/jpeg" else "image/webp"
            return ReencodedPicture(mimeType, bytes)
        }
    }
}

/** Collects at most [limit] bytes. A write past that fails, which ends the encoder. */
internal class LimitedOutput(
    private val limit: Int,
) : ByteArrayOutputStream() {
    /** True once a write was refused. An encoder may report success all the same. */
    var stopped = false
        private set

    /** Adds one byte. */
    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    /** Adds a chunk, or refuses all of it. */
    override fun write(
        b: ByteArray,
        off: Int,
        len: Int,
    ) {
        stopped = stopped || len > limit - count
        if (stopped) throw IOException("picture output limit")
        super.write(b, off, len)
    }
}

/**
 * Turns encoded pictures into [ReencodedPicture]s, one at a time, in the isolated decoder. The [count] pictures of a
 * page share its pixel and output limits, of which [used] output bytes are already spent. One decoder has one time
 * limit. A picture past any limit is left out.
 */
internal class HtmlPictureDecoder(
    count: Int,
    used: Int = 0,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val edge = minOf(MAX_EDGE, sqrt(MAX_PIXELS / count.coerceAtLeast(1)).toInt())
    private var outputLeft = MAX_OUTPUT_BYTES - used
    private var nanosLeft = TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS)

    /** True once the time limit is used up, after which no picture is decoded. */
    val outOfTime get() = TimeUnit.NANOSECONDS.toMillis(nanosLeft) <= 0

    /** True once a picture was left out only because the isolated decoder was busy, still starting or too slow. */
    var missed = false
        private set

    /**
     * The picture in [encoded], whatever its declared type, or null when it is damaged or past a limit. The caller may
     * have only [millisLeft] to wait for it. The isolated decoder also gives nothing while it is busy or starting, so
     * it is asked twice. It refuses a damaged picture the second time without any work.
     */
    suspend fun decode(
        encoded: ByteArray,
        domain: MediaTrustDomain,
        millisLeft: Long = Long.MAX_VALUE,
    ): ReencodedPicture? {
        if (encoded.isEmpty() || encoded.size > HTML_PICTURE_MAX_BYTES) return null
        val result =
            timed(millisLeft) {
                val pixels = pixels(encoded, domain) ?: pixels(encoded, domain)
                when {
                    pixels != null -> CompletedDecode(encode(pixels))
                    encoded.wasRejected() -> CompletedDecode(null)
                    else -> null
                }
            }
        if (result == null) missed = true
        return result?.picture?.also { outputLeft -= it.bytes.size }
    }

    /** A completed decode can deliberately omit a picture because of output limits or a confirmed refusal. */
    private class CompletedDecode(
        val picture: ReencodedPicture?,
    )

    /** True when the isolated decoder had this picture and could not decode it. */
    private fun ByteArray.wasRejected(): Boolean {
        val hash = MediaDecodeReply.sha256Hex(this)
        return MediaRefusalLedger.rejectedAnywhere(hash, SystemClock.elapsedRealtime())
    }

    /** Asks the isolated decoder once. */
    private suspend fun pixels(
        encoded: ByteArray,
        domain: MediaTrustDomain,
    ): Bitmap? =
        decodeOwnedMedia(
            decode = { MediaTrustScope.within(domain) { IsolatedMediaDecoder.decode(encoded, edge, oriented = true) } },
            discard = Bitmap::recycle,
        )

    /** Encodes and releases [pixels]. Null when the result does not fit in what is left of the page's output. */
    private fun encode(pixels: Bitmap): ReencodedPicture? =
        try {
            ReencodedPicture.of(pixels, outputLeft)
        } finally {
            pixels.recycle()
        }

    /**
     * Runs [work] within [millisLeft] and what is left of the page's time. Running out of memory costs the picture, not
     * the page.
     */
    private suspend fun <T : Any> timed(
        millisLeft: Long,
        work: suspend () -> T?,
    ): T? {
        val started = nanoTime()
        return try {
            withContext(Dispatchers.Default) {
                withTimeoutOrNull(minOf(TimeUnit.NANOSECONDS.toMillis(nanosLeft), millisLeft)) { work() }
            }
        } catch (_: OutOfMemoryError) {
            null
        } finally {
            nanosLeft -= nanoTime() - started
        }
    }

    private companion object {
        const val MAX_EDGE = 2048
        const val MAX_PIXELS = 32_000_000.0
        const val MAX_OUTPUT_BYTES = 16 * 1024 * 1024
        const val DEADLINE_SECONDS = 15L
    }
}

/** Reads the encoded picture, calling [onUnavailable] when the read can succeed on another opening. */
internal fun HtmlReaderBytes.payload(
    picture: LiftedPicture,
    onUnavailable: () -> Unit = {},
): ByteArray? {
    val fits = picture.size <= HTML_PICTURE_MAX_BYTES && picture.length <= MAX_PAYLOAD_TEXT
    if (picture.damaged || !fits) return null
    return try {
        Base64.getMimeDecoder().decode(range(picture.start, picture.length).also(::unescapeBase64))
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IOException) {
        onUnavailable()
        null
    } catch (_: OutOfMemoryError) {
        onUnavailable()
        null
    }
}

// Base64 of the largest picture, with room for line breaks.
private const val MAX_PAYLOAD_TEXT = 12 * 1024 * 1024
