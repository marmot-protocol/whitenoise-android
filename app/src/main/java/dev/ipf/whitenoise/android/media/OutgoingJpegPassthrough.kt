package dev.ipf.whitenoise.android.media

import android.content.ContentResolver
import android.net.Uri
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
import java.io.IOException

/**
 * Upper bound on a local content-URI file read into memory once to test whether lossless
 * metadata-stripped JPEG passthrough beats re-encoding. Files larger than 2 MiB always use the
 * streaming `decodeSampledFromUri` path so multi-megabyte photos never buffer whole in RAM.
 */
internal const val LOCAL_JPEG_PASSTHROUGH_MAX_BYTES: Int = 2 * 1024 * 1024

/**
 * Prevents JPEG re-encode bloat when an upright static local JPEG already fits within [maxEdgePx].
 *
 * If [sourceBytes] is an upright JPEG whose dimensions match [finalized] (no downscale or edit),
 * strips untrusted APP/COM metadata segments via [stripJpegMetadata] (retaining only APP0,
 * ICC profiles, and standard 12-byte Adobe APP14 headers) and returns those bytes only when
 * strictly smaller than [finalized]. Keeps [finalized] unchanged whenever re-encoding is smaller,
 * the source needs rotation/scaling, or container stripping fails closed.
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
 * Reads a local image from [uri] and produces a bounded JPEG without re-encode bloat.
 *
 * Small local files (`<=` [maxPassthroughSourceBytes]) are read **once** into a single buffer so
 * decode, thumbhash generation, and optional metadata-stripped JPEG passthrough all operate on
 * the exact same verified bytes (no second URI open or TOCTOU mismatch). Larger or non-JPEG
 * sources stream directly through [MediaPipeline.decodeSampledFromUri] without full buffering.
 */
@Suppress("LongParameterList") // Mirrors MediaPipeline.readDownscaledJpeg plus a test-tunable cap.
internal fun readLocalDownscaledJpeg(
    contentResolver: ContentResolver,
    uri: Uri,
    maxEdgePx: Int,
    quality: Int,
    domain: MediaTrustDomain,
    maxPassthroughSourceBytes: Int = LOCAL_JPEG_PASSTHROUGH_MAX_BYTES,
): MediaPipeline.DownscaledJpeg? {
    val buffered = readBoundedLocalBytes(contentResolver, uri, maxPassthroughSourceBytes)
    if (buffered != null && imageContainerKind(buffered) == ImageContainerKind.Jpeg) {
        val bitmap = MediaPipeline.decodeSampledBitmap(buffered, maxEdgePx, true, domain) ?: return null
        val reencoded = MediaPipeline.finishDownscaledJpeg(bitmap, quality) ?: return null
        return preferSmallerStrippedDownscaledJpeg(buffered, reencoded, maxEdgePx, domain)
    }
    val bitmap = MediaPipeline.decodeSampledFromUri(contentResolver, uri, maxEdgePx, domain) ?: return null
    return MediaPipeline.finishDownscaledJpeg(bitmap, quality)
}

/**
 * Byte-backed helper for already-decoded local JPEG buffers: inspects [sourceBytes] in [domain]
 * and substitutes metadata-stripped JPEG bytes only when [sourceBytes] is already an upright,
 * unscaled JPEG strictly smaller than [reencoded].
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

private fun readBoundedLocalBytes(
    contentResolver: ContentResolver,
    uri: Uri,
    maxBytes: Int,
): ByteArray? =
    try {
        contentResolver.openInputStream(uri)?.use { stream ->
            MediaPipeline.readBoundedBytes(stream, maxBytes)
        }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: RuntimeException) {
        null
    }
