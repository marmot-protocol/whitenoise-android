package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListAttachmentKindFfi
import dev.ipf.marmotkit.GroupSystemEventFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaFileUploadRequestFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.whitenoise.android.core.GroupSystemEvents
import dev.ipf.whitenoise.android.core.GroupSystemPreviewNames
import dev.ipf.whitenoise.android.core.MediaPreviewFallback
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.media.pdf.ArrayPdfBytes
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataResult
import dev.ipf.whitenoise.android.media.pdf.PdfMetadataScrubber
import dev.ipf.whitenoise.android.media.pdf.looksLikePdf
import dev.ipf.whitenoise.android.ui.conversation.DRAFT_FILE_READ_CHUNK_BYTES
import dev.ipf.whitenoise.android.ui.conversation.media.prepareStagingDirectory
import dev.ipf.whitenoise.android.ui.conversation.replaceWithDraftFileBody
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private const val CHAT_PREVIEW_EDIT_KIND = 1009uL

/** Raw presentation inputs; no row, profile, media reference or selected draft. */
internal data class ChatListPreviewInput(
    val plaintext: String,
    val kind: ULong,
    val deleted: Boolean,
    val attachmentKind: ChatListAttachmentKindFfi?,
    val attachmentCount: UInt,
    val groupSystem: GroupSystemEventFfi?,
    val isSticker: Boolean = false,
) {
    override fun toString(): String = "ChatListPreviewInput(redacted)"
}

/** Chat-row preview renderer; fallback callbacks retain the row's lazy precedence. */
@Suppress("LongParameterList")
internal fun projectedChatListPreviewText(
    preview: ChatListPreviewInput?,
    copy: MessageTextCopy = MessageTextCopy.Default,
    empty: String = "No messages yet",
    groupSystemNames: GroupSystemPreviewNames? = null,
    mediaFallback: MediaPreviewFallback? = null,
    latestFallback: (String) -> String,
): String {
    if (preview == null) return latestFallback(empty)
    return when {
        preview.deleted -> copy.deleted
        MessageProjector.isPollKind(preview.kind) -> copy.poll
        preview.kind == CHAT_PREVIEW_EDIT_KIND -> latestFallback(empty)
        MessageProjector.isGroupSystemKind(preview.kind) ->
            GroupSystemEvents.previewText(
                plaintext = preview.plaintext,
                copy = copy.groupSystem,
                structured = preview.groupSystem,
                names = groupSystemNames,
            )
        MessageProjector.isChatKind(preview.kind) && RemoteGiphyMedia.isEnvelopeText(preview.plaintext) ->
            copy.giphyMedia
        preview.plaintext.isNotBlank() -> preview.plaintext
        preview.isSticker -> copy.sticker
        preview.attachmentKind != null -> copy.attachmentLabel(preview.attachmentKind, preview.attachmentCount)
        mediaFallback != null -> mediaFallback.text(copy)
        else -> latestFallback(copy.message)
    }
}

/** A stored draft does not carry consent to send private PDF metadata. */
internal class UnverifiedStoredDraftPdf : IllegalStateException("Stored PDF metadata is unverified")

/** Whether the exact file needs no PDF consent, regardless of its filename or declared media type. Call off Main. */
internal fun File.hasVerifiedDraftPdfMetadata(): Boolean =
    when (PdfMetadataScrubber.inspect(this)) {
        PdfMetadataResult.NotPdf, PdfMetadataResult.Clean -> true
        else -> false
    }

/** Checks the native bytes under the same revision used for upload, never the picker URI or a shelf cache. */
internal suspend fun MarmotInterface.verifySelectedDraftPdfMetadata(
    account: String,
    revision: MessageDraftRevisionFfi,
    attachments: List<PendingAttachment>,
    directory: File,
) {
    for (attachment in attachments) {
        val file = checkNotNull(attachment.draftFile)
        val headerSize = minOf(file.byteCount, 1024L).toInt()
        val header =
            readMessageDraftAttachment(account, revision, file.attachmentId, 0uL, headerSize.toUInt())
                ?: throw UnverifiedStoredDraftPdf()
        if (header.size != headerSize) throw UnverifiedStoredDraftPdf()
        if (looksLikePdf(ArrayPdfBytes(header))) verifyNativePdf(account, revision, file, directory)
    }
}

/** Reads the exact selected file in bounded chunks and owns the private plaintext copy until it is deleted. */
private suspend fun MarmotInterface.verifyNativePdf(
    account: String,
    revision: MessageDraftRevisionFfi,
    file: DraftStoredFile,
    directory: File,
) = withContext(Dispatchers.IO) {
    prepareStagingDirectory(directory)
    val snapshot = File.createTempFile("draft-pdf-", ".pdf", directory)
    try {
        val complete =
            replaceWithDraftFileBody(snapshot, file.byteCount, propagateRevisionConflict = true) { offset ->
                readMessageDraftAttachment(
                    account,
                    revision,
                    file.attachmentId,
                    offset.toULong(),
                    DRAFT_FILE_READ_CHUNK_BYTES.toUInt(),
                )
            }
        if (!complete || !snapshot.hasVerifiedDraftPdfMetadata()) throw UnverifiedStoredDraftPdf()
    } finally {
        snapshot.delete()
    }
}

/** Rechecks the exact retry copy before upload, including copies made by an earlier failing attempt. */
internal suspend fun verifyCopiedDraftPdfMetadata(request: MediaFileUploadRequestFfi) =
    withContext(Dispatchers.IO) {
        for (attachment in request.attachments) {
            val file = File(attachment.sourcePath)
            if (file.length().toULong() != attachment.expectedSize || !file.hasVerifiedDraftPdfMetadata()) {
                throw UnverifiedStoredDraftPdf()
            }
        }
    }
