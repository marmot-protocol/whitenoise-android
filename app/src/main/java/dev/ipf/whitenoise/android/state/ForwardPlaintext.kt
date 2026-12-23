package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.UnverifiedForwardException
import dev.ipf.whitenoise.android.media.attachmentLabel
import dev.ipf.whitenoise.android.media.exportFileName
import dev.ipf.whitenoise.android.media.exportMime
import dev.ipf.whitenoise.android.media.opaqueFile
import dev.ipf.whitenoise.android.media.requireForwardableLocalOnly

/** Keeps native type evidence beside the bytes across both retained and freshly downloaded forwards. */
internal class ForwardPlaintext(
    val bytes: ByteArray,
    private val verification: AttachmentVerificationFfi? = null,
) {
    /** Own the copy we clear after upload. Opaque files must not publish the sender's video or image hints. */
    fun prepare(reference: MediaAttachmentReferenceFfi): PendingAttachment {
        val opaque = verification?.opaqueFile == true
        return PendingAttachment(
            plaintextBytes = bytes.copyOf(),
            mediaType = verification?.exportMime ?: reference.mediaType,
            fileName = verification?.exportFileName ?: reference.attachmentLabel,
            dim = if (opaque) null else reference.dim,
            thumbhash = if (opaque) null else reference.thumbhash,
        )
    }

    /** Own the copy for a local-only retained slot, deriving MIME and filename strictly from MDK verification. */
    fun prepareLocalOnly(): PendingAttachment {
        val verified = verification ?: throw UnverifiedForwardException()
        verified.requireForwardableLocalOnly()
        return PendingAttachment(
            plaintextBytes = bytes.copyOf(),
            mediaType = verified.exportMime,
            fileName = verified.exportFileName,
            dim = null,
            thumbhash = null,
        )
    }
}

/** An over-budget sentinel carries no lease or verdict and must retain its typed size refusal off Main. */
internal fun AttachmentPlaintext.forwardVerification(maxBytes: Long): AttachmentVerificationFfi {
    val oversized =
        this is AttachmentPlaintext.Oversized ||
            (this is AttachmentPlaintext.Bytes && size > maxBytes)
    if (oversized) throw ForwardPayloadTooLargeException()
    return verification ?: throw UnverifiedForwardException()
}
