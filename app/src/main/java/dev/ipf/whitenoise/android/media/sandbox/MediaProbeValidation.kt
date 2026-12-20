package dev.ipf.whitenoise.android.media.sandbox

import android.graphics.Bitmap
import android.os.Bundle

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
    // Checks the vector inspection MIME, dimensions, and orientation before accepting untrusted worker metadata.
    val sizeValid = width <= VIEWER_SVG_SOURCE_EDGE && height <= VIEWER_SVG_SOURCE_EDGE
    val vectorValid = !svg || (sizeValid && mime == "image/svg+xml" && orientation == 1)
    return if (sourceValid && mimeValid && vectorValid) ImageInspection(width, height, mime, orientation) else null
}

/** Validates an explicit inspection reply bundle returned by an isolated still-image worker. */
internal fun validatedInspectionReply(
    result: Bundle,
    svg: Boolean = false,
): ImageInspection? =
    validatedImageInspection(
        result.getInt("width"),
        result.getInt("height"),
        result.getString("mime").orEmpty(),
        result.getInt("orientation"),
        svg = svg,
    )

/** Validates optional source inspection metadata piggybacked on a still-image decode reply. */
internal fun validatedDecodedSourceInspection(result: Bundle): ImageInspection? =
    validatedImageInspection(
        result.getInt("sourceWidth"),
        result.getInt("sourceHeight"),
        result.getString("mime").orEmpty(),
        result.getInt("orientation"),
    )

/** Recycles any bitmap carried by a discarded worker result after a session invalidation. */
internal fun recycleDecodedResult(result: Any?) {
    when (result) {
        is Bitmap -> result.recycle()
        is DecodedImage -> result.bitmap.recycle()
    }
}

/** Validates a PDF inspect/render reply's status, page count, and page/pixel bounds. */
internal fun validPdfReply(
    reply: Bundle,
    page: Int,
    edge: Int,
    render: Boolean,
): Boolean {
    val count = reply.getInt("pdfPages")
    val headerValid =
        reply.getInt("pdfStatus") == 0 &&
            count in 1..PdfPagePolicy.MAX_PAGES &&
            page < count &&
            PdfPagePolicy.size(reply.getInt("pdfWidth").toDouble(), reply.getInt("pdfHeight").toDouble(), edge) != null
    val pixelsValid = !render || PdfPagePolicy.bytes(reply.getInt("width"), reply.getInt("height")) != null
    return headerValid && pixelsValid
}
