package dev.ipf.whitenoise.android.media

import android.content.ContentResolver
import android.net.Uri
import dev.ipf.whitenoise.android.ui.conversation.media.ProviderReadHandle
import dev.ipf.whitenoise.android.ui.conversation.media.openBoundedInputStream

/** Neutral random names for outgoing photos and videos, shaped like the camera's `capture_<random>` names. */
internal object OutgoingMediaNames {
    private val random = java.security.SecureRandom()

    /** A random neutral name for an image of [mediaType]. */
    fun defaultImageFileName(mediaType: String): String =
        randomFileName(
            when (mediaType) {
                "image/png" -> "png"
                "image/webp" -> "webp"
                "image/gif" -> "gif"
                else -> "jpg"
            },
        )

    /** A random neutral name for a video of [mediaType], with the extension its type implies. */
    fun defaultVideoFileName(mediaType: String): String =
        randomFileName(
            when (mediaType.lowercase()) {
                "video/quicktime" -> "mov"
                "video/webm" -> "webm"
                "video/3gpp" -> "3gp"
                "video/x-matroska" -> "mkv"
                else -> "mp4"
            },
        )

    fun randomFileName(extension: String): String {
        val suffix = java.lang.Long.toUnsignedString(random.nextLong())
        return "capture_$suffix.$extension"
    }

    /** Sanitizes an untrusted provider display name and normalizes its extension to `.jpg`. */
    fun safeRecompressedJpegFileName(providerDisplayName: String?): String {
        val safeBase = MediaPipeline.safeDisplayName(providerDisplayName ?: "image.jpg")
        return MediaPipeline.safeDisplayName(MediaPipeline.swapExtensionToJpg(safeBase))
    }
}

/**
 * Like [MediaPipeline.sniffImageMediaType] on a document pick's prefix, but also recognizes HEIC and AVIF stills (a
 * still-image ISO BMFF brand) and TIFF-based photos, which the original-bytes path cannot clean. The result routes the
 * pick to the image sanitizer, which re-encodes it or refuses it.
 */
internal object DocumentImageSniff {
    private const val TIFF_MAGIC_BYTES = 4
    private val TIFF_LITTLE_ENDIAN_MAGIC = byteArrayOf(0x49, 0x49, 0x2A, 0x00)
    private val TIFF_BIG_ENDIAN_MAGIC = byteArrayOf(0x4D, 0x4D, 0x00, 0x2A)

    /** How a document pick is handled: sanitized as an image, read as a raw file, or refused unread. */
    enum class Route { IMAGE, RAW, UNREADABLE }

    /**
     * Routes a document pick of [reportedMime]. A pick whose prefix cannot be read is [Route.UNREADABLE], never
     * [Route.RAW], so a failed inspection cannot let a HEIC or TIFF photo bypass the image sanitizer.
     */
    fun route(
        reportedMime: String,
        contentResolver: ContentResolver,
        uri: Uri,
    ): Route {
        if (reportedMime.startsWith("image/", ignoreCase = true)) return Route.IMAGE
        val header = readHeader(contentResolver, uri)
        return when {
            header == null -> Route.UNREADABLE
            mediaType(header) != null -> Route.IMAGE
            else -> Route.RAW
        }
    }

    /** The first bytes of [uri], or null when the provider could not be read. */
    private fun readHeader(
        contentResolver: ContentResolver,
        uri: Uri,
    ): ByteArray? =
        try {
            contentResolver.openBoundedInputStream(uri, ProviderReadHandle.current())?.use { stream ->
                MediaPipeline.readPrefixBytes(stream, MediaPipeline.ANIMATED_SNIFF_MAX_BYTES)
            }
        } catch (_: java.io.IOException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }

    fun mediaType(header: ByteArray): String? =
        MediaPipeline.sniffImageMediaType(header)
            ?: "image/heif".takeIf { isIsoBmffImage(header) }
            ?: "image/tiff".takeIf { isTiff(header) }

    /** Whether [header] is a complete ISO BMFF file type box naming a still image brand (sequences stay raw). */
    private fun isIsoBmffImage(header: ByteArray): Boolean =
        MediaPipeline.isIsoBmff(header) &&
            MediaPipeline.isoBmffAnimationStatus(header) == ImageAnimationStatus.STATIC

    private fun isTiff(header: ByteArray): Boolean =
        header.size >= TIFF_MAGIC_BYTES &&
            (
                header.copyOfRange(0, TIFF_MAGIC_BYTES).contentEquals(TIFF_LITTLE_ENDIAN_MAGIC) ||
                    header.copyOfRange(0, TIFF_MAGIC_BYTES).contentEquals(TIFF_BIG_ENDIAN_MAGIC)
            )
}
