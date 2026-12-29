package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.decodeOwnedMedia
import dev.ipf.whitenoise.android.media.displayThumbnailEncodingFormat
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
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

        /** Encodes [pixels] as JPEG, or as lossless WebP when any of them is see-through. */
        fun of(pixels: Bitmap): ReencodedPicture? {
            val format = displayThumbnailEncodingFormat(pixels)
            val output = ByteArrayOutputStream()
            if (!pixels.compress(format, QUALITY, output)) return null
            val mimeType = if (format == Bitmap.CompressFormat.JPEG) "image/jpeg" else "image/webp"
            return ReencodedPicture(mimeType, output.toByteArray())
        }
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

    /** The picture in [encoded], whatever its declared type, or null when it is damaged or past a limit. */
    suspend fun decode(
        encoded: ByteArray,
        domain: MediaTrustDomain,
    ): ReencodedPicture? {
        if (encoded.isEmpty() || encoded.size > HTML_PICTURE_MAX_BYTES) return null
        return timed {
            val pixels =
                decodeOwnedMedia(
                    decode = {
                        MediaTrustScope.within(domain) { IsolatedMediaDecoder.decode(encoded, edge, oriented = true) }
                    },
                    discard = Bitmap::recycle,
                )
            pixels?.let(::encode)
        }
    }

    /** Encodes and releases [pixels]. Null when the result would exceed the page's output limit. */
    private fun encode(pixels: Bitmap): ReencodedPicture? =
        try {
            ReencodedPicture.of(pixels)?.takeIf { it.bytes.size <= outputLeft }?.also { outputLeft -= it.bytes.size }
        } finally {
            pixels.recycle()
        }

    /** Runs [work] within what is left of the page's time. Running out of memory costs the picture, not the page. */
    private suspend fun <T : Any> timed(work: suspend () -> T?): T? {
        val started = nanoTime()
        return try {
            withContext(Dispatchers.Default) {
                withTimeoutOrNull(TimeUnit.NANOSECONDS.toMillis(nanosLeft)) { work() }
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

/** The encoded bytes of a lifted picture, or null when they are too large or cannot be read as base64. */
internal fun HtmlReaderBytes.payload(picture: LiftedPicture): ByteArray? {
    if (picture.size > HTML_PICTURE_MAX_BYTES || picture.length > MAX_PAYLOAD_TEXT) return null
    return try {
        Base64.getMimeDecoder().decode(range(picture.start, picture.length))
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IOException) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }
}

// Base64 of the largest picture, with room for line breaks.
private const val MAX_PAYLOAD_TEXT = 12 * 1024 * 1024
