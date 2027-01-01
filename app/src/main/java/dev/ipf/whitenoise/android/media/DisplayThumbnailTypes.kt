package dev.ipf.whitenoise.android.media

import android.graphics.Bitmap
import java.util.concurrent.atomic.AtomicLong

/** Source identity authenticated inside each derivative, independently of its recyclable storage slot. */
internal data class DisplayThumbnailSource(
    val attachmentKey: String,
    val sourceEpoch: ULong,
    val ciphertextTag: String,
    val sourceMessageIdHex: String? = null,
) {
    /** True when [other] is the same authenticated source, ignoring only the optional source message id. */
    fun matchesIgnoringMessageId(other: DisplayThumbnailSource): Boolean {
        val normalized = copy(sourceMessageIdHex = other.sourceMessageIdHex)
        return normalized == other
    }
}

/** Decoded derivative together with its authenticated envelope provenance and generation token. */
internal data class StoredDisplayThumbnail(
    val source: DisplayThumbnailSource,
    val thumbnail: MediaThumbnail,
    val token: DisplayThumbnailToken,
)

/** A source-scoped publication fence retained only while a reader or encoder owns it. */
internal class DisplayThumbnailToken internal constructor(
    internal val source: DisplayThumbnailSource,
    internal val lifetime: Long,
    private val revision: AtomicLong,
    private val capturedRevision: Long,
    internal val admitted: Boolean,
    internal val bodyToken: AttachmentBodyFence.Token?,
) {
    /** A matching source removal retires this token without affecting another attachment. */
    internal fun sourceCurrent(): Boolean {
        val accountCurrent = bodyToken?.let(AttachmentBodyFence::isCurrent) == true
        return revision.get() == capturedRevision && accountCurrent
    }
}

private const val DISPLAY_ALPHA_SHIFT = 24
private const val DISPLAY_OPAQUE_ALPHA = 255

/**
 * The isolated worker returns ARGB_8888 pixels with alpha capability even for JPEGs. Inspect actual alpha off main
 * using one bounded row, rather than treating that storage capability as evidence of transparent content.
 */
@Suppress("ReturnCount") // Opaque metadata fast path, transparent pixel early exit, then fully opaque result.
internal fun displayThumbnailEncodingFormat(bitmap: Bitmap): Bitmap.CompressFormat {
    if (!bitmap.hasAlpha()) return Bitmap.CompressFormat.JPEG
    val row = IntArray(bitmap.width)
    for (y in 0 until bitmap.height) {
        bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
        if (row.any { it ushr DISPLAY_ALPHA_SHIFT != DISPLAY_OPAQUE_ALPHA }) return Bitmap.CompressFormat.WEBP_LOSSLESS
    }
    return Bitmap.CompressFormat.JPEG
}

/** Outcome of reading one edge's slot: keep searching, stop because the slot is stale, or a verified hit. */
internal sealed interface StoredEdgeRead {
    /** No usable slot at this edge. */
    data object Miss : StoredEdgeRead

    /** The slot was removed or invalidated underneath the read, so no sharper or softer edge may be trusted. */
    data object Stale : StoredEdgeRead

    /** A decoded, current derivative. */
    class Hit(
        val stored: StoredDisplayThumbnail,
    ) : StoredEdgeRead
}
