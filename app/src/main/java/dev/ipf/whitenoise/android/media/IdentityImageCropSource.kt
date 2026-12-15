package dev.ipf.whitenoise.android.media

import android.content.ContentResolver
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import androidx.media3.common.PlaybackException
import dev.ipf.whitenoise.android.media.editor.EditorPixelSize
import dev.ipf.whitenoise.android.media.editor.PhotoEditorInspectResult
import dev.ipf.whitenoise.android.media.editor.PhotoEditorRenderer
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaTrustScope
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

/**
 * A picked picture held open long enough for someone to choose its crop.
 *
 * The encoded [bytes] are kept so the final render works from the original pixels, while [preview]
 * is a bounded decode for the screen. Keeping both is what lets a zoomed crop stay sharp: rendering
 * from the preview would publish whatever the screen happened to be showing.
 */
internal class IdentityImageCropSource(
    val bytes: ByteArray,
    val preview: Bitmap,
    val orientedSize: EditorPixelSize,
)

/**
 * Reads [uri] and prepares it for cropping, or returns null when it cannot be shown.
 *
 * A null means the caller should fall through to its existing unsupported-image handling rather
 * than open a crop surface over a picture nobody can see.
 */
@Suppress("TooGenericExceptionCaught") // A picked picture can fail to read in ways the platform does not enumerate.
private suspend fun readSourceOrNull(
    contentResolver: ContentResolver,
    uri: Uri,
    prepareGroupImage: Boolean,
): ByteArray? =
    try {
        if (prepareGroupImage) {
            readGroupIdentityImageSource(contentResolver, uri)
        } else {
            readIdentityImageSource(contentResolver, uri)
        }
    } catch (cancelled: CancellationException) {
        // Leaving the surface cancels this read. Reporting it as unreadable would send the caller
        // down its fallback path and upload a picture nobody is still choosing.
        throw cancelled
    } catch (_: Exception) {
        null
    }

/**
 * Keeps the original encoded pixels and prepares an orientation-aware bounded preview for cropping.
 * Unreadable or undecodable input returns null; cancellation propagates so a departed picker cannot upload.
 */
internal suspend fun loadIdentityImageCropSource(
    contentResolver: ContentResolver,
    uri: Uri,
    renderer: PhotoEditorRenderer = PhotoEditorRenderer(),
    prepareGroupImage: Boolean = false,
): IdentityImageCropSource? {
    val bytes = readSourceOrNull(contentResolver, uri, prepareGroupImage) ?: return null
    // An identity picture is no outgoing pick: its crop source decodes single-use.
    val inspected = renderer.inspect(bytes, MediaTrustDomain.Unique) as? PhotoEditorInspectResult.Success
    val oriented = inspected?.source?.orientedSize
    val preview = oriented?.let { renderer.decodePreview(bytes, MediaTrustDomain.Unique) }
    return if (oriented != null && preview != null) {
        IdentityImageCropSource(bytes = bytes, preview = preview, orientedSize = oriented)
    } else {
        null
    }
}

/** Prepares a verified private attachment with the same group SVG and bounded crop policies as the picker. */
internal suspend fun loadGroupAttachmentCropSource(
    bytes: ByteArray,
    mediaType: String,
): IdentityImageCropSource {
    if (bytes.size > IDENTITY_IMAGE_SOURCE_MAX_BYTES) throw ImageUploadPreparationException.PreparedImageTooLarge
    val source = prepareGroupIdentityImageSource(bytes, mediaType)
    val renderer = PhotoEditorRenderer()
    val inspected = renderer.inspect(source, MediaTrustDomain.Unique) as? PhotoEditorInspectResult.Success
    val oriented = inspected?.source?.orientedSize
    val preview = oriented?.let { renderer.decodePreview(source, MediaTrustDomain.Unique) }
    return if (oriented != null && preview != null) {
        IdentityImageCropSource(source, preview, oriented)
    } else {
        throw ImageUploadPreparationException.UnsupportedImage
    }
}

// True when a playback failure indicates corrupt or missing local attachment
// bytes. DECODING_FAILED is deliberately excluded: Media3 raises it for broad
// decode failures including device/codec bugs on otherwise valid files, so
// invalidating on it would delete a good attachment and force a needless
// re-download that hits the same decoder.
internal fun playbackErrorInvalidatesAttachmentCache(error: PlaybackException): Boolean =
    when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
        -> true
        else -> false
    }

/**
 * Upper bound on a local content-URI file read into memory once to test whether lossless
 * metadata-stripped JPEG passthrough beats re-encoding. Files larger than 2 MiB always use the
 * streaming `decodeSampledFromUri` path so multi-megabyte photos never buffer whole in RAM.
 */
internal const val LOCAL_JPEG_PASSTHROUGH_MAX_BYTES: Int = 2 * 1024 * 1024

/**
 * Prevents JPEG re-encode bloat when an upright static local JPEG already fits within [maxEdgePx].
 *
 * Strips untrusted APP/COM metadata segments via [stripJpegMetadata] and uses the stripped source
 * only when it is strictly smaller than [finalized], contains no rotation/scaling/edit, and passes
 * [hasOnlySafePassthroughJpegSegments] (dropping APP0 thumbnails, ICC profiles, and unknown markers).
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
    return if (stripped.size < finalized.bytes.size && hasOnlySafePassthroughJpegSegments(stripped)) {
        finalized.copy(bytes = stripped)
    } else {
        finalized
    }
}

/**
 * Reads a local image from [uri] and produces a bounded JPEG without re-encode bloat.
 *
 * Checks the provider's declared size first so large camera photos (`>` [maxPassthroughSourceBytes])
 * stream directly through [MediaPipeline.decodeSampledFromUri] with zero redundant I/O. Small local
 * files (`<=` [maxPassthroughSourceBytes]) are read **once** into a single buffer; non-JPEG buffers
 * decode directly from that buffer without reopening [uri], and JPEG buffers evaluate lossless
 * metadata-stripped passthrough against the exact same decoded bytes.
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
    val declaredSize = queryDeclaredLocalSize(contentResolver, uri)
    val buffered =
        if (declaredSize > maxPassthroughSourceBytes.toLong()) {
            null
        } else {
            readBoundedLocalBytes(contentResolver, uri, maxPassthroughSourceBytes)
        }
    return if (buffered != null) {
        MediaPipeline
            .decodeSampledBitmap(buffered, maxEdgePx, true, domain)
            ?.let { MediaPipeline.finishDownscaledJpeg(it, quality) }
            ?.let { reencoded ->
                if (imageContainerKind(buffered) == ImageContainerKind.Jpeg) {
                    preferSmallerStrippedDownscaledJpeg(buffered, reencoded, maxEdgePx, domain)
                } else {
                    reencoded
                }
            }
    } else {
        MediaPipeline
            .decodeSampledFromUri(contentResolver, uri, maxEdgePx, domain)
            ?.let { MediaPipeline.finishDownscaledJpeg(it, quality) }
    }
}

/**
 * Byte-backed helper for already-decoded local JPEG buffers: runs the in-process metadata strip,
 * strict segment allowlist, and size comparison **before** calling [IsolatedMediaDecoder.inspect]
 * so sources that re-encode smaller never pay an extra isolated IPC round-trip.
 */
@Suppress("ReturnCount") // Each eligibility check fails closed back to the already-reencoded JPEG.
internal fun preferSmallerStrippedDownscaledJpeg(
    sourceBytes: ByteArray,
    reencoded: MediaPipeline.DownscaledJpeg,
    maxEdgePx: Int,
    domain: MediaTrustDomain,
): MediaPipeline.DownscaledJpeg {
    if (imageContainerKind(sourceBytes) != ImageContainerKind.Jpeg) return reencoded
    val stripped = stripJpegMetadata(sourceBytes) ?: return reencoded
    if (stripped.size >= reencoded.bytes.size || !hasOnlySafePassthroughJpegSegments(stripped)) return reencoded
    val info =
        MediaTrustScope.within(domain) { IsolatedMediaDecoder.inspect(sourceBytes) }
            ?: return reencoded
    if (info.mime != MediaPipeline.RECOMPRESSED_MIME) return reencoded
    if (MediaPipeline.exifOrientationRequiresPixelTransform(info.orientation)) return reencoded
    if (info.width != reencoded.width || info.height != reencoded.height) return reencoded
    if (maxOf(info.width, info.height) > maxEdgePx) return reencoded
    return reencoded.copy(bytes = stripped)
}

/** Queries the provider's declared byte size for [uri] without reading payload bytes, or `-1L` when unknown. */
@Suppress("ReturnCount") // Falls back cleanly across resolver query and descriptor metadata.
private fun queryDeclaredLocalSize(
    contentResolver: ContentResolver,
    uri: Uri,
): Long {
    val queried =
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) cursor.getLong(index) else -1L
            } ?: -1L
        } catch (_: RuntimeException) {
            -1L
        }
    if (queried >= 0L) return queried
    return try {
        contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
    } catch (_: IOException) {
        -1L
    } catch (_: SecurityException) {
        -1L
    } catch (_: RuntimeException) {
        -1L
    }
}

/** Reads up to [maxBytes] from [uri] in one pass, returning null when the stream exceeds [maxBytes] or fails. */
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
