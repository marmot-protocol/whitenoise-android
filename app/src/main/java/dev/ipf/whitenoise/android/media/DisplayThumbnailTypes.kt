package dev.ipf.whitenoise.android.media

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
