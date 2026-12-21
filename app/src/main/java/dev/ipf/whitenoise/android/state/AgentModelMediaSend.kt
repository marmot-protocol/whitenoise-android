package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.SendSummaryFfi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Publishes a retained send under the group commit lock after checking its live composer model choice. */
internal suspend fun ConversationController.publishQueuedMedia(
    account: String,
    key: String,
    tempId: String,
    retained: RetainedMediaUpload,
    references: List<MediaAttachmentReferenceFfi>,
): SendSummaryFfi =
    appState.withGroupCommitLock(account, group.groupIdHex) {
        val accepted =
            admitComposerMediaAgentPrompt(account, retained) {
                requireOptimisticSendNotCancelled(key)
                currentCoroutineContext().ensureActive()
                retained.admissionDispatched = true
                mediaPublisher?.invoke(account, group.groupIdHex, references, retained.caption)
                    ?: admitRetainedMedia(account, references, retained, tempId)
            }
        val stagedReply = retained.takeStagedReplyForAcceptance()
        recordOptimisticSendAcceptance(key, accepted)
        if (stagedReply != null) consumeAcceptedReplyDraft(account, stagedReply)
        accepted
    }

/** Publishes a queued composer prompt under the group commit lock after checking its live recipients and model. */
internal suspend fun ConversationController.admitComposerMediaAgentPrompt(
    account: String,
    retained: RetainedMediaUpload,
    publish: suspend () -> SendSummaryFfi,
): SendSummaryFfi {
    if (!retained.checksAgentModelBeforePublish) return publish()
    val progress = retainedAgentRequestProgress()
    val groupId = group.groupIdHex
    val choices =
        appState.nativeAgentModelChoicesForPrompt(
            progress,
            account,
            groupId,
            retained.caption.orEmpty(),
            retained.replyTarget,
        ) ?: throw AgentModelPromptHeld()
    appState.requireMatchingAgentModelChoices(retained.releasedModelChoices, choices)
    val admitted =
        appState.admitAgentModelPrompt(progress, account, groupId, choices.models, allowFollowUp = false)
            ?: throw AgentModelPromptHeld()
    return publish().also { admitted.forEach(progress::finishModelPrompt) }
}

/** Retains composer ownership for the publication check even if the media first has to upload or Retry. */
internal fun ConversationController.QueuedAttachmentSend.trackComposerAttachmentPrompt(
    controller: ConversationController,
    composerSelection: Boolean = false,
    releasedModelChoices: AgentModelPromptChoices? = null,
): ConversationController.QueuedAttachmentSend =
    also {
        controller.retainedMediaUploads.get(key)?.let { retained ->
            retained.checksAgentModelBeforePublish = true
            retained.releasedModelChoices = releasedModelChoices
            if (composerSelection) retained.draftHandling = RetainedDraftHandling.COMPOSER_SELECTION
        }
    }
