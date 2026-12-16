package dev.ipf.whitenoise.android.media.sandbox

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Recycles the probe-owned poster; callers must stop using that bitmap after disposal.
 */
internal fun disposeProbe(probe: MediaProbe) {
    probe.poster?.recycle()
}

/**
 * Accepts bounded source geometry, duration in milliseconds and poster allocation/shape.
 * Returns the same probe on success; refusal recycles its poster and returns null.
 */
internal fun validateMediaProbe(
    probe: MediaProbe,
    edge: Int,
): MediaProbe? {
    val dimensionsValid =
        (probe.width == 0 && probe.height == 0) || MediaDecodePolicy.sourceAllowed(probe.width, probe.height)
    val bitmap = probe.poster
    val bitmapValid =
        bitmap == null ||
            (
                MediaDecodePolicy.pixelBytes(
                    bitmap.width,
                    bitmap.height,
                    edge,
                    MediaDecodePolicy.MAX_OUTPUT_BYTES,
                ) != null &&
                    bitmap.allocationByteCount <= MediaDecodePolicy.MAX_OUTPUT_BYTES
            )
    return if (dimensionsValid && bitmapValid && probe.durationMs in 0..MAX_MEDIA_DURATION_MS) {
        probe
    } else {
        disposeProbe(probe)
        null
    }
}

/** A compromised decoder's metadata is untrusted even when its ticket and Binder are genuine. */
internal fun validatedImageInspection(
    width: Int,
    height: Int,
    mime: String,
    orientation: Int,
    svg: Boolean = false,
): ImageInspection? {
    val sourceValid =
        MediaDecodePolicy.sourceAllowed(width, height) &&
            orientation in 1..MediaDecodePolicy.MAX_EXIF_ORIENTATION
    val mimeValid =
        mime.length <= MediaDecodePolicy.MAX_MIME_CHARS &&
            (svg || !mime.substringBefore(';').trim().equals("image/svg+xml", ignoreCase = true))
    val sizeValid = width <= VIEWER_SVG_SOURCE_EDGE && height <= VIEWER_SVG_SOURCE_EDGE
    val vectorValid = !svg || (sizeValid && mime == "image/svg+xml" && orientation == 1)
    return if (sourceValid && mimeValid && vectorValid) ImageInspection(width, height, mime, orientation) else null
}

/** Encoded-source coordinates, not a preview's pixels or EXIF-oriented coordinates. */
internal data class MediaImageRegion(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top

    fun validFor(
        width: Int,
        height: Int,
    ): Boolean = left >= 0 && top >= 0 && right > left && bottom > top && right <= width && bottom <= height
}

/** Rotate raw RGBA pixels only; no compressed format is parsed in the parent process. */
@Suppress("MagicNumber") // Packed RGBA byte offsets and orthogonal rotation arithmetic.
internal object NativeMediaPixels {
    /**
     * Copies packed RGBA pixels by an orthogonal rotation without parsing compressed bytes.
     * Requires distinct source/target objects and adequate capacities; callers must also avoid aliased
     * backing storage. Duplicate views preserve the caller buffers' positions and limits.
     */
    fun rotate(
        source: ByteBuffer,
        target: ByteBuffer,
        width: Int,
        height: Int,
        degrees: Int,
    ) {
        require(degrees == 90 || degrees == 180 || degrees == 270)
        val count =
            checkNotNull(
                MediaDecodePolicy.pixelBytes(width, height, MediaDecodePolicy.MAX_EDGE, source.capacity()),
            )
        require(target.capacity() >= count && source !== target)
        val input = source.duplicate().order(ByteOrder.BIG_ENDIAN)
        val output = target.duplicate().order(ByteOrder.BIG_ENDIAN)
        val outputWidth = if (degrees == 180) width else height
        for (y in 0 until height) {
            for (x in 0 until width) {
                val destination =
                    when (degrees) {
                        90 -> x * outputWidth + (height - 1 - y)
                        180 -> (height - 1 - y) * outputWidth + (width - 1 - x)
                        else -> (width - 1 - x) * outputWidth + y
                    }
                output.putInt(destination * 4, input.getInt((y * width + x) * 4))
            }
        }
    }
}
