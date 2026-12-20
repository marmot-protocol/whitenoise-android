package dev.ipf.whitenoise.android.media.sandbox

/** Local codec resource ceilings, independent of the shared attachment transfer policy. */
internal object MediaDecodePolicy {
    const val MAX_INPUT_BYTES = 64 * 1024 * 1024
    const val MAX_EDGE = 4096
    const val MAX_OUTPUT_BYTES = 64 * 1024 * 1024
    const val MAX_SOURCE_EDGE = 32768
    const val MAX_SOURCE_PIXELS = 200_000_000L
    const val DEADLINE_MS = 8000L
    const val WATCHDOG_MS = 6000L
    const val VIEWER_SINGLE_PASS_MAX_DURATION_MS = 60_000L

    /** What a retry keeps of its budget while it waits for the worker ahead: a worker's start, one decode, its exit. */
    const val RETRY_RESERVE_MS = 2000L

    /** What a paired exchange keeps back from waiting on its second reply, so retirement can still be confirmed. */
    const val PAIR_RETIREMENT_RESERVE_MS = 1000L
    const val VERSION = 3
    const val PDF_INSPECT = 17
    const val PDF_RENDER_PAGE = 18
    const val DECODE = 1
    const val INSPECT = 2
    const val SVG = 3
    const val RESPONSE = 4
    const val PROBE = 5
    const val WAVEFORM = 6
    const val DEBUG_HANG = 7
    const val EXIF = 8
    const val RETIRE = 9
    const val REGION = 10
    const val DEBUG_BAD_REPLY = 11
    const val VIEWER_SVG_INSPECT = 15
    const val VIEWER_SVG_REGION = 16
    const val DEBUG_REPLY_KINDS = 4
    const val DEBUG_CANARY = 12
    const val DEBUG_IGNORE_RETIRE = 13
    const val DEBUG_STUBBORN_HANG = 14
    const val MAX_REGION_DECODE_PIXELS = 16_777_216L
    const val WAVEFORM_DEADLINE_MS = 40000L
    const val REFUSAL_TTL_MS = 60000L
    const val MAX_REFUSALS = 64
    const val SVG_EDGE = 1024
    const val MAX_MIME_CHARS = 64
    const val MAX_EXIF_ORIENTATION = 8
    const val DEBUG_HANG_MS = 30000L
    const val MAX_REPLY_BYTES = 4096
    const val STAGING_CHUNK_BYTES = 16 * 1024

    fun outputCapacity(edge: Int): Int? =
        edge.takeIf { it in 1..MAX_EDGE }?.let {
            (it.toLong() * it * Int.SIZE_BYTES).takeIf { size -> size <= MAX_OUTPUT_BYTES }?.toInt()
        }

    fun sourceAllowed(
        width: Int,
        height: Int,
    ): Boolean =
        width in 1..MAX_SOURCE_EDGE &&
            height in 1..MAX_SOURCE_EDGE &&
            width.toLong() * height <= MAX_SOURCE_PIXELS

    /**
     * Sampling for an admitted edge and source-bounded region. A codec whose output is wider than `ARGB_8888`
     * ([bytesPerPixel] above 4, such as a 16-bit PNG's `RGBA_F16`) samples further so its intermediate stays within
     * the same byte budget, which can leave the region below the requested edge; the viewer upscales that tile.
     * Admission of the region and four-byte decodes are unchanged.
     */
    fun regionSampleSize(
        region: MediaImageRegion,
        edge: Int,
        bytesPerPixel: Int = Int.SIZE_BYTES,
    ): Int? {
        var sample = 1
        while (maxOf(region.width, region.height) / (sample * 2) >= edge) sample *= 2
        if (regionDecodePixels(region, sample) > MAX_REGION_DECODE_PIXELS) return null
        while (regionDecodePixels(region, sample) * bytesPerPixel > MAX_REGION_DECODE_PIXELS * Int.SIZE_BYTES) {
            sample *= 2
        }
        return sample
    }

    private fun regionDecodePixels(
        region: MediaImageRegion,
        sample: Int,
    ): Long = ((region.width.toLong() + sample - 1) / sample) * ((region.height.toLong() + sample - 1) / sample)

    fun pixelBytes(
        width: Int,
        height: Int,
        edge: Int,
        capacity: Int,
    ): Int? =
        if (width in 1..edge && height in 1..edge && edge in 1..MAX_EDGE) {
            (width.toLong() * height * Int.SIZE_BYTES)
                .takeIf { it <= capacity && it <= MAX_OUTPUT_BYTES }
                ?.toInt()
        } else {
            null
        }
}

/** Validated image bounds, MIME type, and EXIF orientation read inside the isolated decoder worker. */
data class ImageInspection(
    val width: Int,
    val height: Int,
    val mime: String,
    val orientation: Int,
)

/** Android rejects hyphens; unsigned generations also remain valid after the signed counter wraps. */
internal fun workerInstanceName(
    lane: String,
    generation: Int,
): String = "${lane}_${Integer.toUnsignedString(generation)}"
