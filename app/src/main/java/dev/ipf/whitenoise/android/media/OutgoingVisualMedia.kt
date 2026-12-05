package dev.ipf.whitenoise.android.media

import android.content.ContentResolver
import android.net.Uri
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/** Names one prepared attachment using only its output MIME, without exposing the provider's file name. */
internal fun privateVisualMediaName(mediaType: String): String {
    val type = mediaType.lowercase()
    val video = type.startsWith("video/")
    val extension =
        when (type) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/gif" -> "gif"
            "image/webp" -> "webp"
            "video/quicktime" -> "mov"
            "video/x-matroska" -> "mkv"
            "video/webm" -> "webm"
            else -> MimeTypeMap.getSingleton().getExtensionFromMimeType(type) ?: if (video) "mp4" else "bin"
        }
    val kind = if (video) "video" else "image"
    return "${kind}_${UUID.randomUUID()}.$extension"
}

/** Reads only a small prefix to catch images that the Files provider reports as an unrelated MIME type. */
internal fun isImageDocumentPick(
    resolver: ContentResolver,
    uri: Uri,
    mime: String,
): Boolean {
    if (mime.startsWith("image/", ignoreCase = true)) return true
    val prefix =
        try {
            resolver.openInputStream(uri)?.use { MediaPipeline.readPrefixBytes(it, DOCUMENT_IMAGE_PREFIX_BYTES) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    return prefix != null && isDocumentImageContent(prefix)
}

/** Recognizes common image signatures, TIFF-based stills and ISO image brands before the raw document path. */
internal fun isDocumentImageContent(bytes: ByteArray): Boolean {
    val commonImage = imageContainerKind(bytes) != null
    return commonImage || isTiffStill(bytes) || isIsoStill(bytes)
}

/** Checks the upload snapshot, returning null when the copy can no longer be read. */
internal fun File.hasDocumentImageContent(): Boolean? =
    try {
        inputStream().use { isDocumentImageContent(MediaPipeline.readPrefixBytes(it, DOCUMENT_IMAGE_PREFIX_BYTES)) }
    } catch (_: IOException) {
        null
    }

/** TIFF and DNG use either byte order for the same version field. */
private fun isTiffStill(bytes: ByteArray): Boolean {
    val signature = if (bytes.size >= Int.SIZE_BYTES) ByteBuffer.wrap(bytes).int else return false
    return signature in tiffSignatures
}

/** Inspects the existing major/compatible brand classifier only for a complete leading ftyp header. */
private fun isIsoStill(bytes: ByteArray): Boolean {
    if (bytes.size < FTYP_HEADER_BYTES) return false
    val reader = ScrubReader(ArrayScrubStore(bytes))
    return reader.u32(Int.SIZE_BYTES.toLong()).toInt() == IsoBoxTypes.FTYP &&
        IsoBrands.classify(reader) == IsoBrand.StillImage
}

/** Covers the supported prefix probe, including a normal ftyp box and all of its compatible brands. */
private const val DOCUMENT_IMAGE_PREFIX_BYTES = 4096
private const val FTYP_HEADER_BYTES = 16
private val tiffSignatures = setOf(0x49492A00, 0x4D4D002A, 0x49492B00, 0x4D4D002B)
