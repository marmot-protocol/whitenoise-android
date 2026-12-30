package dev.ipf.whitenoise.android.media

import java.io.InputStream
import java.io.SequenceInputStream

/** How far into a PNG its chunks are followed. Profiles, text, EXIF and provenance data end well before this. */
internal const val PNG_ANIMATION_WALK_MAX_BYTES: Long = 8L * 1024 * 1024

private const val PNG_SKIP_BUFFER_BYTES = 4096

/**
 * Whether the image in [stream] is animated. Every format is decided from a short prefix, except PNG: the chunks
 * before its pixel data have no size limit, so they are followed further, up to [PNG_ANIMATION_WALK_MAX_BYTES].
 */
@Suppress("MissingUseCall") // The caller owns [stream] and closes it; the wrappers hold nothing else to release.
internal fun sniffImageAnimationStatus(stream: InputStream): ImageAnimationStatus {
    val header = MediaPipeline.readPrefixBytes(stream, MediaPipeline.ANIMATED_SNIFF_MAX_BYTES)
    return if (isPng(header)) {
        val source = SequenceInputStream(header.inputStream(), stream).buffered()
        pngAnimationStatus(source, PNG_ANIMATION_WALK_MAX_BYTES)
    } else {
        MediaPipeline.imageAnimationStatus(header)
    }
}

/**
 * Follows PNG chunk headers from the start of [source], within its first [maxBytes], to the animation control chunk
 * or the first pixel data. Chunk bodies are read past and never kept, so memory use does not depend on their declared
 * length. A file that ends or passes the limit first stays [ImageAnimationStatus.INDETERMINATE].
 */
@Suppress("ReturnCount") // Chunk sentinels make the bounded walk's terminal states explicit.
internal fun pngAnimationStatus(
    source: InputStream,
    maxBytes: Long,
): ImageAnimationStatus {
    val skipBuffer = ByteArray(PNG_SKIP_BUFFER_BYTES)
    var walked = PNG_SIGNATURE.size.toLong()
    if (!source.readPast(walked, skipBuffer)) return ImageAnimationStatus.INDETERMINATE
    while (walked + PNG_CHUNK_HEADER_BYTES <= maxBytes) {
        val header = MediaPipeline.readPrefixBytes(source, PNG_CHUNK_HEADER_BYTES)
        if (header.size < PNG_CHUNK_HEADER_BYTES) return ImageAnimationStatus.INDETERMINATE
        when (ascii(header, PNG_CHUNK_TYPE_OFFSET, PNG_CHUNK_TYPE_BYTES)) {
            "acTL" -> return ImageAnimationStatus.ANIMATED
            "IDAT" -> return ImageAnimationStatus.STATIC
        }
        val bodyAndCrc = u32be(header, 0) + PNG_CHUNK_OVERHEAD - PNG_CHUNK_HEADER_BYTES
        walked += PNG_CHUNK_HEADER_BYTES + bodyAndCrc
        if (walked > maxBytes || !source.readPast(bodyAndCrc, skipBuffer)) return ImageAnimationStatus.INDETERMINATE
    }
    return ImageAnimationStatus.INDETERMINATE
}

/** Reads and drops [count] bytes through [buffer]; false when the stream ends first. */
private fun InputStream.readPast(
    count: Long,
    buffer: ByteArray,
): Boolean {
    var remaining = count
    while (remaining > 0) {
        val read = read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
        if (read <= 0) return false
        remaining -= read
    }
    return true
}
