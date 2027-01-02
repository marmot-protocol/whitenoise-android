package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftSendClearToken
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.RetainedMediaUpload
import dev.ipf.whitenoise.android.state.clearDraftAfterSuccessfulSend
import dev.ipf.whitenoise.android.state.consumeAcceptedReplyDraft
import dev.ipf.whitenoise.android.state.keepDictatedCaption
import dev.ipf.whitenoise.android.state.optimisticSendIsMdkOwnedOrUnknown
import dev.ipf.whitenoise.android.state.rollbackTransformedReplyDraft
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.trackComposerAttachmentPrompt
import dev.ipf.whitenoise.android.ui.conversation.share.VCARD_MIME_TYPE
import dev.ipf.whitenoise.android.ui.conversation.share.attachedVCardContact
import dev.ipf.whitenoise.android.ui.conversation.share.formatContactShareText
import dev.ipf.whitenoise.android.ui.conversation.share.isStandaloneAgentMentionCaption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** One reply owns one native draft/album; ordinary sends retain the existing document grouping. */
@Suppress("LongParameterList") // Prepared media, caption, reply target, timing, and admission guard.
internal suspend fun ConversationMediaSender.seedPreparedAttachments(
    prepared: ConversationMediaSender.PreparedStagedAttachments,
    caption: String?,
    outboundVisibleStartedAtElapsedMs: Long,
    replyTarget: String?,
    replyVersion: Long,
    presentationId: String? = null,
    admission: StagedSendAdmission = StagedSendAdmission(draftCaption = caption),
): List<ConversationController.QueuedAttachmentSend> {
    if (replyTarget != null) {
        return listOfNotNull(
            controller
                .queueAttachments(
                    attachments = prepared.images + prepared.documents.attachments,
                    caption = caption,
                    canQueue = {
                        admission.matchesReply(controller.replySelectionVersion, replyVersion) && admission.canQueue()
                    },
                    outboundVisibleStartedAtElapsedMs = outboundVisibleStartedAtElapsedMs,
                    replyTarget = replyTarget,
                    replyVersion = replyVersion,
                    beforeQueue = admission.handover::claimAfterAdmission,
                    draftCaption = admission.draftCaption ?: caption,
                    detachedReply = admission.handover.detachedReply,
                )?.trackComposerAttachmentPrompt(controller)
                // A reply settles only after its upload, but its message is already visible and final.
                ?.also { admission.handover.published() },
        )
    }
    val seeded = mutableListOf<ConversationController.QueuedAttachmentSend>()
    if (prepared.images.isNotEmpty()) {
        queueStagedRow(prepared.images, caption, outboundVisibleStartedAtElapsedMs, presentationId, admission)
            ?.let(seeded::add)
    }
    val captionConsumedByImages = prepared.images.isNotEmpty()
    prepared.documents.attachments.forEachIndexed { index, attachment ->
        val userCaption = if (!captionConsumedByImages && index == 0) caption else null
        // A raw .vcf goes out like the contact picker's share: text/vcard
        // plus a name/phone caption, so every bubble draws the same card.
        // A caption the user typed wins over the generated one.
        val contact = withContext(Dispatchers.Default) { attachedVCardContact(attachment) }
        val itemAttachment = if (contact == null) attachment else attachment.copy(mediaType = VCARD_MIME_TYPE)
        val itemCaption =
            when {
                userCaption == null -> contact?.let(::formatContactShareText)
                contact != null && isStandaloneAgentMentionCaption(userCaption) ->
                    "$userCaption\n${formatContactShareText(contact)}"
                else -> userCaption
            }
        queueStagedRow(
            listOf(itemAttachment),
            itemCaption,
            outboundVisibleStartedAtElapsedMs,
            presentationId,
            admission,
        )?.let(seeded::add)
    }
    controller.keepDictatedCaption(seeded.firstOrNull(), admission.handover.dictatedCaption)
    seeded.forEach { send -> send.trackComposerAttachmentPrompt(controller, composerSelection = true) }
    return seeded
}

/** Adds one pending message of a non-reply send, unless the send was taken back before its first message. */
private suspend fun ConversationMediaSender.queueStagedRow(
    attachments: List<PendingAttachment>,
    caption: String?,
    startedAtElapsedMs: Long,
    presentationId: String?,
    admission: StagedSendAdmission,
): ConversationController.QueuedAttachmentSend? =
    controller.queueAttachments(
        attachments = attachments,
        caption = caption,
        canQueue = admission.canQueue,
        replyTarget = null,
        beforeQueue = admission.handover::claimAfterAdmission,
        outboundVisibleStartedAtElapsedMs = startedAtElapsedMs,
        presentationId = presentationId,
    )

/**
 * Drives upload settlement for [seeded]. A rejected reply restores any transformed draft before unlocking the
 * composer while Retry keeps its own snapshot; the durable acceptance callback avoids capturing upload byte arrays.
 */
internal suspend fun ConversationMediaSender.settleStagedUpload(
    seeded: List<ConversationController.QueuedAttachmentSend>,
    releases: List<() -> Unit>?,
    pendingClear: DraftSendClearToken?,
    isReply: Boolean,
    completion: StagedMediaSendCompletion,
) {
    var replyAccepted = false
    var completedNormally = false
    val tracked = seeded.map { it to controller.retainedMediaUploads.get(it.key) }
    tracked.forEach { (_, upload) -> upload?.draftSendClearToken = pendingClear }
    try {
        uploadStagedAttachments(seeded, releases) {
            val shouldClearDraft =
                if (isReply) {
                    replyAccepted = true
                    completion.acceptAndShouldClearDraft()
                } else {
                    true
                }
            if (shouldClearDraft) {
                pendingClear?.let { appState.clearDraftAfterSuccessfulSend(it, textOnly = !isReply) }
            }
        }
        completedNormally = true
    } finally {
        if (isReply && !replyAccepted) {
            withContext(NonCancellable) { rollbackPreAcceptanceReplies(tracked, completedNormally) }
            completion.reject()
        }
    }
}

/**
 * Settles each staged reply draft when the initial attempt ends without reporting acceptance through its callback.
 * Definite pre-acceptance failures restore the prior draft; proven MDK ownership cleans up matching sent rows
 * immediately; uncertain post-dispatch outcomes disable rollback while retaining cleanup identity for late recovery.
 */
private suspend fun ConversationMediaSender.rollbackPreAcceptanceReplies(
    tracked: List<Pair<ConversationController.QueuedAttachmentSend, RetainedMediaUpload?>>,
    completedNormally: Boolean,
) {
    tracked.forEach { (queued, retained) ->
        if (retained == null) return@forEach
        val mdkOwnedOrUnknown = controller.optimisticSendIsMdkOwnedOrUnknown(queued.key)
        when {
            !mdkOwnedOrUnknown && !retained.admissionDispatched ->
                controller.rollbackTransformedReplyDraft(queued.account, retained)
            completedNormally ->
                when (probeMdkReplyAdmission(queued.account, queued.tempId)) {
                    MdkReplyAdmissionStatus.UNACCEPTED ->
                        if (!mdkOwnedOrUnknown) {
                            controller.rollbackTransformedReplyDraft(queued.account, retained)
                        } else {
                            retained.retainStagedReplyForAcceptanceOnly()
                        }
                    MdkReplyAdmissionStatus.ACCEPTED ->
                        retained.takeStagedReplyForAcceptance()?.let {
                            controller.consumeAcceptedReplyDraft(queued.account, it)
                        }
                    MdkReplyAdmissionStatus.UNCERTAIN -> retained.retainStagedReplyForAcceptanceOnly()
                }
            else -> retained.retainStagedReplyForAcceptanceOnly()
        }
    }
}

/** Native probe outcome deciding between rollback, immediate acceptance cleanup, and deferred acceptance cleanup. */
private enum class MdkReplyAdmissionStatus {
    UNACCEPTED,
    ACCEPTED,
    UNCERTAIN,
}

/** Queries MDK's durable ownership of [token] after a completed admission attempt failed to report acceptance. */
private suspend fun ConversationMediaSender.probeMdkReplyAdmission(
    account: String,
    token: String,
): MdkReplyAdmissionStatus =
    runCatchingCancellable {
        when (appState.marmotIo { localSendStatus(account, controller.group.groupIdHex, token) }) {
            LocalSendStatusFfi.Rejected,
            LocalSendStatusFfi.RefusedNewMembers,
            null,
            -> MdkReplyAdmissionStatus.UNACCEPTED
            is LocalSendStatusFfi.Completed,
            is LocalSendStatusFfi.Queued,
            is LocalSendStatusFfi.EngineOwned,
            -> MdkReplyAdmissionStatus.ACCEPTED
        }
    }.getOrDefault(MdkReplyAdmissionStatus.UNCERTAIN)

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
