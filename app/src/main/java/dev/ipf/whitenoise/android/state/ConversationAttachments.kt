package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.core.IndexedAttachment
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.media.sandbox.MediaRefusalLedger
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSet

/** Accepted and rejected attachments of a timeline row keyed by protocol index; the projected outcome list wins. */
internal fun ConversationController.attachmentSetFor(item: TimelineMessage): MessageAttachmentSet =
    item.projected?.media?.let { outcomes ->
        MessageAttachmentSet(
            accepted = MessageAttachments.accepted(outcomes),
            rejected = MessageAttachments.rejected(outcomes),
        )
    } ?: MessageAttachmentSet(accepted = attachmentsFor(item.record), rejected = emptyList())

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
 * Lifts the decode quarantine of a loaded row's content a deliberate Retry targets, so it decodes again at once
 * (#4902). A row this controller never loaded, such as the media library's, is forgiven by Retry admission instead,
 * which finds it in MDK's history before the viewer reloads it.
 */
internal fun ConversationController.forgiveRetriedAttachment(
    messageIdHex: String,
    attachmentIndex: Int,
) {
    messageById[messageIdHex]
        ?.let { attachmentsFor(it) }
        ?.firstOrNull { it.index == attachmentIndex }
        ?.let { MediaRefusalLedger.forgive(it.value.plaintextSha256) }
}
