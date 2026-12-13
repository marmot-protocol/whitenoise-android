package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MessageDraftAttachmentInputFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.core.exceedsOutgoingMessageLimit
import dev.ipf.whitenoise.android.core.isMediaReferenceRefusal
import java.util.UUID

/**
 * Publishes the composer's text with one engine call, the way the app sent before 0.10.0.
 *
 * Routing text through MDK's revision-safe draft cost three further calls — reading the selected
 * draft, re-reading it for attachments, and writing the revision — all inside the conversation's
 * commit lock and all ahead of the publish. The write also raced the composer's own debounced
 * draft writer, so the common "type, then send" case reached `MessageDraftRevisionConflict` and
 * fell back to this same direct send after paying for the round trip.
 *
 * Nothing is lost by skipping it: text typed after Send survives because the keystroke advances
 * the draft generation, which makes `beginSuccessfulSendCleanup` decline to delete the draft the
 * send did not carry. Media still submits its revision — see [sendComposerMedia] — because the
 * attachment descriptors have to match what MDK holds.
 */
internal suspend fun MarmotInterface.sendComposerText(
    accountRef: String,
    groupIdHex: String,
    replyTargetMessageIdHex: String?,
    text: String,
): SendSummaryFfi =
    if (replyTargetMessageIdHex != null) {
        replyToMessage(accountRef, groupIdHex, replyTargetMessageIdHex, text)
    } else {
        sendText(accountRef, groupIdHex, text)
    }

/**
 * Admits a detached dictation to MDK's durable send queue only when the native draft has no staged
 * attachments. Like the mounted composer's send, admission returns before relay publication: the
 * pending row exists once it returns, so the dictation controls release with it instead of waiting
 * for relays. One token covers the logical send, so a retried admission probes MDK before sending.
 */
@Suppress("ReturnCount")
internal suspend fun WhiteNoiseAppState.sendDetachedDictationText(request: ConversationDictationSendRequest): Boolean {
    val replyTarget = request.replyToMessageIdHex?.takeIf(String::isNotBlank)
    if (replyTarget != null && !isPublishableReplyTarget(replyTarget)) {
        request.onDispatchRejectedBeforeTransport()
        return false
    }
    val pendingClear = captureDraftForSend(request.accountRef, request.groupIdHex)
    val addressed = addressDetachedDictationForAgent(request.accountRef, request.groupIdHex, request.payload)
    if (exceedsOutgoingMessageLimit(addressed.trim())) {
        present(R.string.toast_message_too_long)
        request.onDispatchRejectedBeforeTransport()
        return false
    }
    val clientToken = UUID.randomUUID().toString()
    val progress = retainedConversationStates.agentRequestProgress(request.accountRef, request.groupIdHex)
    var consumedModels = emptyList<AgentModelChange>()
    val summary =
        withConversationTextSendOrder(request.accountRef, request.groupIdHex) {
            retryPendingConversationSend(
                connectivityRecoveryGeneration = validatedConnectivityRecoveryGeneration,
                retryableFailure = { isTransientRelaySendError(it) || isTransientRuntimeWorkerError(it) },
            ) { attempt ->
                withGroupCommitLock(request.accountRef, request.groupIdHex) {
                    if (attempt == 1) {
                        val changes =
                            detachedDictationAgentModelChanges(
                                progress,
                                request.accountRef,
                                request.groupIdHex,
                                addressed,
                                replyTarget,
                            ) ?: return@withGroupCommitLock null
                        consumedModels =
                            admitAgentModelPrompt(
                                progress,
                                request.accountRef,
                                request.groupIdHex,
                                changes,
                                allowFollowUp = false,
                            ) ?: return@withGroupCommitLock null
                    }
                    marmotIo(MarmotTraceSection.TEXT_SEND) {
                        admitDetachedDictationText(request, replyTarget, addressed, clientToken, attempt > 1)
                    }
                }
            }
        }
    return if (summary == null) {
        request.onDispatchRejectedBeforeTransport()
        false
    } else {
        consumedModels.forEach(progress::finishModelPrompt)
        settleDetachedDictationSend(request, summary, pendingClear)
    }
}

/** Admits only a matching text-only draft on the first attempt. Retries probe their existing token. */
private suspend fun MarmotInterface.admitDetachedDictationText(
    request: ConversationDictationSendRequest,
    replyTarget: String?,
    text: String,
    clientToken: String,
    probeExistingAdmission: Boolean,
): SendSummaryFfi? {
    val canAdmit =
        probeExistingAdmission ||
            selectedDraftOrNull(request.accountRef, request.groupIdHex)?.let { selected ->
                val storedReply = selected.draft?.replyToMessageIdHex?.takeIf(String::isNotBlank)
                val replyOk = storedReply == null || storedReply.equals(replyTarget, ignoreCase = true)
                selected.draft?.mediaAttachments.isNullOrEmpty() && replyOk
            } == true
    if (!canAdmit) return null
    return sendComposerTextWithToken(
        account = request.accountRef,
        group = request.groupIdHex,
        replyTarget = replyTarget,
        text = text,
        token = clientToken,
        probeExistingAdmission = probeExistingAdmission,
    )
}

/** Keeps unprojected native ownership recoverable and clears only accepted text for this send. */
private fun WhiteNoiseAppState.settleDetachedDictationSend(
    request: ConversationDictationSendRequest,
    summary: SendSummaryFfi,
    pendingClear: DraftSendClearToken?,
): Boolean {
    // Without a projected message, retained native ownership still needs dictation recovery.
    // False keeps delivery unknown and the existing claim; it never authorizes another send.
    if (summary.messageIds.isEmpty() && summary.acceptDisposition != SendAcceptDispositionFfi.PUBLISHED) return false
    pendingClear?.let { clearDraftAfterSuccessfulSend(it, textOnly = true) }
    runCatching(request.onPendingShown)
    if (summary.acceptDisposition == SendAcceptDispositionFfi.PUBLISHED ||
        summary.acceptDisposition == SendAcceptDispositionFfi.ACCEPTED_PENDING
    ) {
        request.onTextSendSettled(true)
    }
    return true
}

/**
 * Submits a captured reply revision unchanged, or a matching non-reply composer draft.
 * A captured reply conflict is terminal for that revision; it never falls back to an unrelated send.
 * A token-bound non-reply send whose draft no longer matches, because it changed after the upload, is admitted as its
 * own snapshot under that token and leaves the draft alone (#4902). Only a send without a token uses the unkeyed send.
 */
@Suppress("ReturnCount", "LongParameterList")
internal suspend fun MarmotInterface.sendComposerMedia(
    accountRef: String,
    groupIdHex: String,
    references: List<MediaAttachmentReferenceFfi>,
    caption: String?,
    clientToken: String? = null,
    replyRevision: MessageDraftRevisionFfi? = null,
): SendSummaryFfi {
    if (clientToken != null) recoveredLocalSend(accountRef, groupIdHex, clientToken)?.let { return it }
    if (replyRevision != null) {
        requireNotNull(clientToken) { "captured media replies require token-bound admission" }
        return admitLocalSend(accountRef, groupIdHex, clientToken) {
            sendMessageDraftWithClientToken(accountRef, replyRevision, references, clientToken)
        }
    }
    val selected = selectedDraftOrNull(accountRef, groupIdHex)?.takeIf { it.draft?.replyToMessageIdHex == null }
    val content = selected?.draft
    if (selected != null && content != null && draftDescribes(content, references)) {
        val submitted =
            saveDraftForSend(accountRef, selected, caption.orEmpty(), content.replyToMessageIdHex)
                ?.let { revision ->
                    if (clientToken == null) {
                        sendDraftOrNull(accountRef, revision, references)
                    } else {
                        admitLocalSend(accountRef, groupIdHex, clientToken) {
                            sendMessageDraftWithClientToken(accountRef, revision, references, clientToken)
                        }
                    }
                }
        if (submitted != null) return submitted
    }
    return if (clientToken == null) {
        sendMediaAttachments(accountRef, groupIdHex, references, caption)
    } else {
        // Ownership was probed above, so a retry of the same token reaches MDK's own duplicate check only.
        admitLocalSend(accountRef, groupIdHex, clientToken, probeExistingAdmission = false) {
            sendPreparedMediaWithClientToken(accountRef, groupIdHex, references, caption, clientToken, null)
        }
    }
}

/** Whether the selected draft's attachment descriptors line up one-to-one with the prepared references. */
internal fun draftDescribes(
    draft: SelectedMessageDraftContentFfi,
    references: List<MediaAttachmentReferenceFfi>,
): Boolean =
    draft.mediaAttachments.size == references.size &&
        draft.mediaAttachments.zip(references).all { (descriptor, reference) ->
            descriptor.fileName == reference.fileName && descriptor.mediaType == reference.mediaType
        }

/** Whether an upload's ordered (file name, media type) descriptors are exactly those the selected draft owns. */
internal fun draftDescribesUpload(
    draft: SelectedMessageDraftContentFfi,
    descriptors: List<Pair<String, String>>,
): Boolean =
    draft.mediaAttachments.size == descriptors.size &&
        draft.mediaAttachments.zip(descriptors).all { (descriptor, upload) ->
            descriptor.fileName == upload.first && descriptor.mediaType == upload.second
        }

/** Whether the selected non-reply draft holds exactly these ordered (file name, media type) uploads. */
internal fun MarmotInterface.draftDescribesComposerUpload(
    accountRef: String,
    groupIdHex: String,
    descriptors: List<Pair<String, String>>,
): Boolean =
    selectedDraftOrNull(accountRef, groupIdHex)
        ?.draft
        ?.let { it.replyToMessageIdHex == null && draftDescribesUpload(it, descriptors) } == true

@Suppress("SwallowedException") // Each caller handles an unavailable selected draft at its send boundary.
internal fun MarmotInterface.selectedDraftOrNull(
    accountRef: String,
    groupIdHex: String,
): SelectedMessageDraftFfi? =
    try {
        selectedMessageDraft(accountRef, groupIdHex)
    } catch (unavailable: MarmotKitException) {
        null
    }

/**
 * Makes the selected draft say exactly what is being sent, keeping attachments MDK already holds, file-backed
 * ones included.
 * Returns the revision to submit, or null when there is no draft or it moved underneath the send.
 */
internal fun MarmotInterface.saveDraftForSend(
    accountRef: String,
    selected: SelectedMessageDraftFfi,
    content: String,
    replyToMessageIdHex: String?,
): MessageDraftRevisionFfi? {
    val draft = selected.draft ?: return null
    return saveRevisionOrNull(accountRef, selected, draft, content, replyToMessageIdHex)
}

/** Saves the send's caption and reply against [selected], or returns null when another writer moved it. */
@Suppress("SwallowedException") // A revision conflict means another writer won; the caller falls back to a direct send.
private fun MarmotInterface.saveRevisionOrNull(
    accountRef: String,
    selected: SelectedMessageDraftFfi,
    draft: SelectedMessageDraftContentFfi,
    content: String,
    replyToMessageIdHex: String?,
): MessageDraftRevisionFfi? {
    if (draft.content == content && draft.replyToMessageIdHex == replyToMessageIdHex) return selected.revision
    // Keep every attachment by id: MDK copies no body again and unlinks no file the draft holds.
    val attachments = draft.mediaAttachments.map { MessageDraftAttachmentInputFfi.Retained(it.id) }
    return try {
        saveMessageDraftInputsIfRevision(accountRef, selected.revision, content, replyToMessageIdHex, attachments)
            .revision
    } catch (conflict: MarmotKitException.MessageDraftRevisionConflict) {
        null
    }
}

/** Sends the stored draft, or returns null when MDK refuses it in a way the direct send can retry. */
@Suppress("SwallowedException") // Conflicts and descriptor mismatches are handled by the direct-send fallback.
private suspend fun MarmotInterface.sendDraftOrNull(
    accountRef: String,
    revision: MessageDraftRevisionFfi,
    references: List<MediaAttachmentReferenceFfi>,
): SendSummaryFfi? =
    try {
        sendMessageDraft(accountRef, revision, references)
    } catch (conflict: MarmotKitException.MessageDraftRevisionConflict) {
        null
    } catch (invalid: MarmotKitException.InvalidMessageDraft) {
        null
    } catch (refused: MarmotKitException) {
        if (!refused.isMediaReferenceRefusal()) throw refused
        null
    }
