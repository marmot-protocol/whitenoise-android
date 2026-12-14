package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.attachmentLabel
import dev.ipf.whitenoise.android.media.opaqueFile
import dev.ipf.whitenoise.android.media.permitsPreview
import dev.ipf.whitenoise.android.media.verifiedMime
import java.io.File
import java.io.IOException

/** Keeps the name and MIME that belong to the held playback bytes together for both gallery and share. */
internal data class VideoExport(
    val file: File,
    val fileName: String,
    val mediaType: String,
)

/**
 * A playback cache hit has lost its in-memory verdict. Request only the native metadata again, and never use
 * a sender's extension when a received video can no longer be verified. Local uploads may predate native storage.
 */
internal suspend fun File.videoExport(
    reference: MediaAttachmentReferenceFfi,
    mine: Boolean,
    lookup: suspend () -> AttachmentVerificationFfi?,
): VideoExport {
    val verification = documentVerification ?: if (mine && reference.sourceEpoch == 0uL) null else lookup()
    return when {
        verification == null && mine -> VideoExport(this, reference.attachmentLabel, reference.mediaType)
        verification?.opaqueFile == true -> VideoExport(this, verification.fileName, GENERIC_BINARY_MIME)
        verification?.permitsPreview("video/*") == true ->
            VideoExport(this, verification.fileName, verification.verifiedMime)
        else -> throw IOException("video export lacks verified metadata")
    }
}
