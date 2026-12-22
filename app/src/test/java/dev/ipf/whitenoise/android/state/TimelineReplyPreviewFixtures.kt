package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.TimelineReplyPreviewFfi

/** Builds a new reply preview and uses the caller's document when one is supplied. */
internal fun timelineReplyPreviewRecord(
    messageIdHex: String,
    sender: String,
    plaintext: String,
    contentTokens: MarkdownDocumentFfi = StateRecords.markdown(),
    kind: ULong = 9uL,
    mediaJson: String? = null,
    media: List<MediaAttachmentOutcomeFfi> = emptyList(),
    deleted: Boolean = false,
    invalidationStatus: String? = null,
): TimelineReplyPreviewFfi =
    TimelineReplyPreviewFfi(
        messageIdHex = messageIdHex,
        sender = sender,
        plaintext = plaintext,
        contentTokens = contentTokens,
        kind = kind,
        mediaJson = mediaJson,
        media = media,
        deleted = deleted,
        invalidationStatus = invalidationStatus,
        retentionSeconds = null,
        retentionExpiresAt = null,
        replyToMessageIdHex = null,
        thread = null,
        deletionSource = DeletionSourceFfi.UNKNOWN,
        sticker = null,
    )
