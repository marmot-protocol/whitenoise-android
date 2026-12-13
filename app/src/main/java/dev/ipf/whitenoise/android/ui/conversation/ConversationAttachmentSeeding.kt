package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.trackComposerAttachmentPrompt
import dev.ipf.whitenoise.android.ui.conversation.share.VCARD_MIME_TYPE
import dev.ipf.whitenoise.android.ui.conversation.share.attachedVCardContact
import dev.ipf.whitenoise.android.ui.conversation.share.formatContactShareText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One reply owns one native draft/album; ordinary sends retain the existing document grouping. */
internal suspend fun ConversationMediaSender.seedPreparedAttachments(
    prepared: ConversationMediaSender.PreparedStagedAttachments,
    caption: String?,
    outboundVisibleStartedAtElapsedMs: Long,
    replyTarget: String?,
    replyVersion: Long,
    presentationId: String? = null,
): List<ConversationController.QueuedAttachmentSend> {
    if (replyTarget != null) {
        return listOfNotNull(
            controller
                .queueAttachments(
                    attachments = prepared.images + prepared.documents.attachments,
                    caption = caption,
                    canQueue = { controller.replySelectionVersion == replyVersion },
                    outboundVisibleStartedAtElapsedMs = outboundVisibleStartedAtElapsedMs,
                    replyTarget = replyTarget,
                    replyVersion = replyVersion,
                )?.trackComposerAttachmentPrompt(controller),
        )
    }
    val seeded = mutableListOf<ConversationController.QueuedAttachmentSend>()
    if (prepared.images.isNotEmpty()) {
        controller
            .queueAttachments(
                attachments = prepared.images,
                caption = caption,
                replyTarget = null,
                outboundVisibleStartedAtElapsedMs = outboundVisibleStartedAtElapsedMs,
                presentationId = presentationId,
            )?.let(seeded::add)
    }
    val captionConsumedByImages = prepared.images.isNotEmpty()
    prepared.documents.attachments.forEachIndexed { index, attachment ->
        val userCaption = if (!captionConsumedByImages && index == 0) caption else null
        // A raw .vcf goes out like the contact picker's share: text/vcard
        // plus a name/phone caption, so every bubble draws the same card.
        // A caption the user typed wins over the generated one.
        val contact = withContext(Dispatchers.Default) { attachedVCardContact(attachment) }
        val itemAttachment = if (contact == null) attachment else attachment.copy(mediaType = VCARD_MIME_TYPE)
        val itemCaption = userCaption ?: contact?.let(::formatContactShareText)
        controller
            .queueAttachments(
                attachments = listOf(itemAttachment),
                caption = itemCaption,
                replyTarget = null,
                outboundVisibleStartedAtElapsedMs = outboundVisibleStartedAtElapsedMs,
                presentationId = presentationId,
            )?.let(seeded::add)
    }
    seeded.forEach { it.trackComposerAttachmentPrompt(controller, composerSelection = true) }
    return seeded
}
