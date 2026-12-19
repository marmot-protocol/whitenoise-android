package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.state.AgentModelPromptChoices
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftSendClearToken
import dev.ipf.whitenoise.android.state.RetainedMediaUpload
import dev.ipf.whitenoise.android.state.clearDraftAfterSuccessfulSend
import dev.ipf.whitenoise.android.state.isDraftStored
import dev.ipf.whitenoise.android.state.optimisticSendIsMdkOwnedOrUnknown
import dev.ipf.whitenoise.android.state.rollbackTransformedReplyDraft
import dev.ipf.whitenoise.android.state.trackComposerAttachmentPrompt
import dev.ipf.whitenoise.android.ui.conversation.share.VCARD_MIME_TYPE
import dev.ipf.whitenoise.android.ui.conversation.share.attachedVCardContact
import dev.ipf.whitenoise.android.ui.conversation.share.formatContactShareText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** One reply owns one native draft/album; ordinary sends retain the existing document grouping. */
@Suppress("LongParameterList") // Prepared media, caption, reply target, timing, model choices, and admission guard.
internal suspend fun ConversationMediaSender.seedPreparedAttachments(
    prepared: ConversationMediaSender.PreparedStagedAttachments,
    caption: String?,
    outboundVisibleStartedAtElapsedMs: Long,
    replyTarget: String?,
    replyVersion: Long,
    presentationId: String? = null,
    releasedModelChoices: AgentModelPromptChoices? = null,
    admission: StagedSendAdmission = StagedSendAdmission(draftCaption = caption),
): List<ConversationController.QueuedAttachmentSend> {
    if (replyTarget != null) {
        return listOfNotNull(
            controller
                .queueAttachments(
                    attachments = prepared.images + prepared.documents.attachments,
                    caption = caption,
                    canQueue = { controller.replySelectionVersion == replyVersion && admission.canQueue() },
                    outboundVisibleStartedAtElapsedMs = outboundVisibleStartedAtElapsedMs,
                    replyTarget = replyTarget,
                    replyVersion = replyVersion,
                    draftCaption = admission.draftCaption ?: caption,
                )?.trackComposerAttachmentPrompt(controller, releasedModelChoices = releasedModelChoices),
        )
    }
    val seeded = mutableListOf<ConversationController.QueuedAttachmentSend>()
    if (prepared.images.isNotEmpty()) {
        controller
            .queueAttachments(
                attachments = prepared.images,
                caption = caption,
                canQueue = admission.canQueue,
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
                canQueue = admission.canQueue,
                replyTarget = null,
                outboundVisibleStartedAtElapsedMs = outboundVisibleStartedAtElapsedMs,
                presentationId = presentationId,
            )?.let(seeded::add)
    }
    seeded.forEachIndexed { index, send ->
        send.trackComposerAttachmentPrompt(
            controller,
            composerSelection = true,
            releasedModelChoices = releasedModelChoices.takeIf { index == 0 },
        )
    }
    return seeded
}

/** A rejected attempt restores any transformed reply draft before unlocking the composer; Retry keeps its snapshot. */
internal suspend fun ConversationMediaSender.settleStagedUpload(
    seeded: List<ConversationController.QueuedAttachmentSend>,
    releases: List<() -> Unit>?,
    pendingClear: DraftSendClearToken?,
    isReply: Boolean,
    completion: StagedMediaSendCompletion,
) {
    var replyAccepted = false
    val tracked = seeded.map { it to controller.retainedMediaUploads.get(it.key) }
    val uploads = tracked.mapNotNull { it.second }
    uploads.forEach { it.draftSendClearToken = pendingClear }
    val sendsStoredFiles = uploads.any { it.isDraftStored }
    try {
        uploadStagedAttachments(seeded, releases) {
            if (isReply) {
                replyAccepted = true
                uploads.forEach { it.clearTransformedReplyRollback() }
                completion.accept()
            }
            pendingClear?.let { appState.clearDraftAfterSuccessfulSend(it, textOnly = !isReply || sendsStoredFiles) }
        }
    } finally {
        if (isReply && !replyAccepted) {
            withContext(NonCancellable) { rollbackPreAcceptanceReplies(tracked) }
            completion.reject()
        }
    }
}

/** Restores each transformed reply draft that definitely ended before MDK acceptance, then releases rollback state. */
private suspend fun ConversationMediaSender.rollbackPreAcceptanceReplies(
    tracked: List<Pair<ConversationController.QueuedAttachmentSend, RetainedMediaUpload?>>,
) {
    tracked.forEach { (queued, retained) ->
        if (retained == null) return@forEach
        if (controller.optimisticSendIsMdkOwnedOrUnknown(queued.key)) {
            retained.clearTransformedReplyRollback()
        } else {
            controller.rollbackTransformedReplyDraft(queued.account, retained)
        }
    }
}

/** Uploads seeded sends in order; durable acceptance releases each source owner and clears the draft only once. */
private suspend fun ConversationMediaSender.uploadStagedAttachments(
    seeded: List<ConversationController.QueuedAttachmentSend>,
    releases: List<() -> Unit>?,
    clearDraft: (() -> Unit)?,
) {
    seeded.forEachIndexed { index, queued ->
        controller.uploadQueued(
            seeded = queued,
            onDurablyAccepted = {
                if (index == 0) clearDraft?.invoke()
                releases?.get(index)?.invoke()
            },
        )
    }
}
