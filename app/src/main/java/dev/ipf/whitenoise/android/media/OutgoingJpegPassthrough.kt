package dev.ipf.whitenoise.android.media

import android.content.ContentResolver
import android.net.Uri
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
import java.io.IOException

/**
 * Maximum metadata overhead above [reencoded] size we will read from a content URI when checking
 * whether a lossless metadata-stripped source JPEG beats a re-encoded JPEG. Bounds heap allocation
 * so large multi-megabyte camera photos are never buffered whole in RAM.
 */
private const val MAX_STRIPPED_JPEG_METADATA_OVERHEAD_BYTES = 128L * 1024L

/**
 * Prevents JPEG re-encode bloat when an upright static JPEG already fits within [maxEdgePx].
 *
 * If [sourceBytes] is an upright JPEG whose dimensions match [finalized] (no downscale or edit),
 * strips all untrusted metadata via [stripJpegMetadata] and returns those bytes when strictly
 * smaller than [finalized]. Keeps [finalized] unchanged whenever re-encoding is smaller, the
 * source needs rotation/scaling, or container stripping fails closed.
 */
@Suppress("LongParameterList", "ReturnCount") // Guards fail closed in order before returning stripped bytes.
internal fun preferSmallerStrippedJpeg(
    sourceBytes: ByteArray,
    finalized: MediaPipeline.FinalizedImage,
    sourceWidth: Int,
    sourceHeight: Int,
    exifOrientation: Int,
    maxEdgePx: Int,
): MediaPipeline.FinalizedImage {
    if (finalized.mediaType != MediaPipeline.RECOMPRESSED_MIME) return finalized
    if (imageContainerKind(sourceBytes) != ImageContainerKind.Jpeg) return finalized
    if (MediaPipeline.exifOrientationRequiresPixelTransform(exifOrientation)) return finalized
    if (sourceWidth != finalized.width || sourceHeight != finalized.height) return finalized
    if (maxOf(sourceWidth, sourceHeight) > maxEdgePx) return finalized
    val stripped = stripJpegMetadata(sourceBytes) ?: return finalized
    return if (stripped.size < finalized.bytes.size) finalized.copy(bytes = stripped) else finalized
}

/**
 * Byte-backed [MediaPipeline.DownscaledJpeg] counterpart to [preferSmallerStrippedJpeg].
 * Inspects [sourceBytes] in [domain] and substitutes metadata-stripped original JPEG bytes only
 * when the source is already an upright, unscaled JPEG strictly smaller than [reencoded].
 */
@Suppress("ReturnCount") // Each eligibility check fails closed back to the already-reencoded JPEG.
internal fun preferSmallerStrippedDownscaledJpeg(
    sourceBytes: ByteArray,
    reencoded: MediaPipeline.DownscaledJpeg,
    maxEdgePx: Int,
    domain: MediaTrustDomain,
): MediaPipeline.DownscaledJpeg {
    if (imageContainerKind(sourceBytes) != ImageContainerKind.Jpeg) return reencoded
    val info =
        MediaTrustScope.within(domain) { IsolatedMediaDecoder.inspect(sourceBytes) }
            ?: return reencoded
    if (info.mime != MediaPipeline.RECOMPRESSED_MIME) return reencoded
    if (MediaPipeline.exifOrientationRequiresPixelTransform(info.orientation)) return reencoded
    if (info.width != reencoded.width || info.height != reencoded.height) return reencoded
    if (maxOf(info.width, info.height) > maxEdgePx) return reencoded
    val stripped = stripJpegMetadata(sourceBytes) ?: return reencoded
    return if (stripped.size < reencoded.bytes.size) reencoded.copy(bytes = stripped) else reencoded
}

/**
 * URI-backed counterpart to [preferSmallerStrippedDownscaledJpeg]. Reads at most the re-encoded
 * byte count plus a small metadata margin so large sources never allocate unbounded RAM.
 */
internal fun preferSmallerStrippedUriJpeg(
    contentResolver: ContentResolver,
    uri: Uri,
    reencoded: MediaPipeline.DownscaledJpeg,
    maxEdgePx: Int,
    domain: MediaTrustDomain,
): MediaPipeline.DownscaledJpeg {
    val cap =
        minOf(
            reencoded.bytes.size.toLong() + MAX_STRIPPED_JPEG_METADATA_OVERHEAD_BYTES,
            MediaPipeline.EDITED_MAX_ENCODED_BYTES.toLong(),
        ).toInt()
    val sourceBytes =
        try {
            contentResolver.openInputStream(uri)?.use { stream ->
                MediaPipeline.readBoundedBytes(stream, cap)
            }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        } ?: return reencoded
    return preferSmallerStrippedDownscaledJpeg(sourceBytes, reencoded, maxEdgePx, domain)
}
