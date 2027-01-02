package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationFollowUpOwner.Phase

/**
 * Points the waiting recordings of an ended edit at the chat's draft, unless the person dropped a running one.
 * A kept one that still records stops here: once promoted it would be an ordinary recording that a pause can send.
 */
internal fun ConversationDictationController.keepFinishedEditRecordings(
    endedByUser: Boolean,
    disposition: EditDisposition,
    ended: (ConversationDictationTarget) -> Boolean,
) {
    val newestBefore = followUp.pending
    followUp.queue =
        followUp.queue.map { pending ->
            val recorded = pending.phase == Phase.Sealed || (pending.phase == Phase.Capturing && !endedByUser)
            if (recorded && ended(pending.target)) {
                // Send only ever filled the edit, so it must not publish these words as a message.
                val mode = pending.mode?.let { ConversationDictationDeliveryMode.PasteIntoDraft }
                pending.copy(target = draftOf(pending.target), mode = mode)
            } else {
                pending
            }
        }
    val newest = followUp.pending
    if (newest?.phase == Phase.Capturing && newest != newestBefore) {
        sealFollowUp(ConversationDictationDeliveryMode.PasteIntoDraft)
    }
    parkedRecoveries.replaceAll { parked ->
        if (ended(parked.failure.target)) withoutEdit(parked, disposition) else parked
    }
}

/**
 * Points a set-aside recording at the chat's draft. The words recognized so far were saved in the edit and went with
 * it, unless its message was deleted. Then the draft takes them at once, because Discard may come instead of Retry.
 */
private fun ConversationDictationController.withoutEdit(
    parked: ParkedRecovery,
    disposition: EditDisposition,
): ParkedRecovery {
    val edit = parked.failure.target
    val draft = draftOf(edit)
    if (disposition == EditDisposition.Copied) parked.draft.carryCopiedPrefix(parked.failure.sessionId, edit, draft)
    val words = parked.failure.retainedTranscript?.takeIf { it.isNotBlank() && disposition != EditDisposition.Closed }
    val kept = parked.failure.copy(target = draft, retainedTranscript = words)
    if (words == null) return parked.copy(failure = kept)
    val saved = parked.draft.recover(kept.sessionId, draft, words)
    if (saved) publishDraftRevision(draft)
    return parked.copy(failure = kept.copy(draftRecovered = saved))
}

/** Ends the current dictation of an edit that is gone and keeps its audio and unsaved words for the chat's draft. */
internal fun ConversationDictationController.keepEndedEditSpeech(
    edit: ConversationDictationTarget,
    disposition: EditDisposition,
) {
    val sessionId = state.sessionId ?: return
    val draft = draftOf(edit)
    if (disposition == EditDisposition.Copied) completion.draftRecovery.carryCopiedPrefix(sessionId, edit, draft)
    val words =
        (state as? ConversationDictationState.Failed)
            ?.retainedTranscript
            .orEmpty()
            .ifBlank { accumulatedTranscript.trim().ifBlank { completion.transcript.trim() } }
    // Only a normal close settles the edit. A deleted message needs draft recovery, which uses the
    // transferred receipt to avoid repeating words already present in the copied revision.
    val settled =
        disposition == EditDisposition.Closed && completion.draftRecovery.hasSavedTranscript(sessionId, edit, words)
    val unsaved = if (settled) "" else words
    val failure = retainedAudioFailure ?: ConversationDictationFailure.Unknown
    completion.intent.reset()
    completion.intent.choose(ConversationDictationDeliveryMode.PasteIntoDraft)
    when {
        callerAudioHasPendingOr(false) ->
            failWithRetainedCallerAudio(sessionId, draft, failure, recognizedTranscript = unsaved)
        unsaved.isNotBlank() ->
            fail(
                sessionId,
                draft,
                failure,
                captureEnd = DictationFailureCapture.Cancel,
                retainedTranscript = unsaved,
            )
        else -> cancelSession()
    }
}

/** A take that already opened its microphone can keep going when the timeline clears its deleted reply. */
internal fun ConversationDictationController.recordingTargetAvailable(target: ConversationDictationTarget): Boolean =
    recognitionTargetAvailable(target) ||
        (
            state.target == target &&
                captureDeadlineElapsedMillis != null &&
                !draftTargetRemoved &&
                replyMessageGone(target) &&
                targetAvailable(target.accountRef, target.groupIdHex) &&
                targetReplyAvailable(target.accountRef, target.groupIdHex, null) == true
        )

/** A mounted chat can tell us that a message is gone even while its reply or edit remains selected. */
internal fun ConversationDictationController.messageGone(target: ConversationDictationTarget): Boolean =
    editedMessageDeleted(target) || replyMessageGone(target)

/** Whether the mounted chat has confirmed deletion of this take's original reply. */
internal fun ConversationDictationController.replyMessageGone(target: ConversationDictationTarget): Boolean =
    target.replyToMessageIdHex != null &&
        runCatching { targetReplyDeleted(target.accountRef, target.groupIdHex, target.replyToMessageIdHex) }
            .getOrDefault(false)

/**
 * Where a failing dictation keeps its words. When its message is gone, both recovery and the next Retry go to
 * the chat's draft, even if the first write is refused.
 */
internal fun ConversationDictationController.reachableTarget(
    sessionId: Long,
    target: ConversationDictationTarget,
) = if (messageGone(target) || completion.replyDeleted) {
    completion.intent.reset()
    completion.intent.choose(ConversationDictationDeliveryMode.PasteIntoDraft)
    if (target.editingMessageId == null) {
        completion.draftRecovery.withoutReply(sessionId, target)
    } else {
        draftOf(target)
    }
} else {
    target
}

/** A deleted destination can recover to a draft, so a failed Send must lose permission to send again. */
internal fun ConversationDictationFailure.forRecoveryTarget(changed: Boolean): ConversationDictationFailure =
    if (changed && this == ConversationDictationFailure.SendBlocked) ConversationDictationFailure.Unknown else this

/** The unsent draft of the chat in which the message of [edit] was being edited. */
private fun ConversationDictationController.draftOf(edit: ConversationDictationTarget): ConversationDictationTarget {
    val draft = runCatching { readDraft(edit.accountRef, edit.groupIdHex) }.getOrNull()
    return edit.withoutReply().copy(
        capturedDraft = draft?.value?.copy(composition = null) ?: TextFieldValue(),
        capturedDraftRevision = draft?.revision ?: 0L,
        editingMessageId = null,
    )
}
