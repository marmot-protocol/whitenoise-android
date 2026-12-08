package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.core.IndexedAttachment
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.media.sandbox.MediaRefusalLedger

/** Accepted attachments of a timeline row keyed by protocol index; the projected outcome list wins. */
fun ConversationController.attachmentsFor(item: TimelineMessage): List<IndexedAttachment> =
    item.projected?.media?.let(MessageAttachments::accepted) ?: attachmentsFor(item.record)

/** Accepted references in protocol order, for callers that never derive an attachment index from position. */
fun ConversationController.mediaReferencesFor(item: TimelineMessage): List<MediaAttachmentReferenceFfi> {
    val attachments = attachmentsFor(item)
    return attachments.map { it.value }
}

/** Accepted references of a record in protocol order; see [attachmentsFor] for index-aware callers. */
fun ConversationController.mediaReferencesFor(record: AppMessageRecordFfi): List<MediaAttachmentReferenceFfi> {
    val attachments = attachmentsFor(record)
    return attachments.map { it.value }
}

/**
 * Lifts the decode quarantine of the content a deliberate Retry targets, so it decodes again at once (#4902). A
 * controller that never loaded its timeline, such as the media library's, finds the reference in MDK's history.
 */
internal fun ConversationController.forgiveRetriedAttachment(
    messageIdHex: String,
    attachmentIndex: Int,
    request: AttachmentTransferRequest,
) {
    val loaded = messageById[messageIdHex]?.let { attachmentsFor(it) }?.firstOrNull { it.index == attachmentIndex }
    if (loaded != null) {
        MediaRefusalLedger.forgive(loaded.value.plaintextSha256)
    } else {
        appState.launchMutation {
            appState.resolveAttachmentReference(request)?.let { MediaRefusalLedger.forgive(it.plaintextSha256) }
        }
    }
}
