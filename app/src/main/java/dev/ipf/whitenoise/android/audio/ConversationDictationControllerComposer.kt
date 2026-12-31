package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationState.Failed

/** Whether the dictation target can still accept text, treating a failed check as unavailable. */
internal fun ConversationDictationController.targetAvailableOrFalse(
    accountRef: String,
    groupIdHex: String,
): Boolean = runCatching { targetAvailable(accountRef, groupIdHex) }.getOrDefault(false)

/**
 * An explicit fresh Dictate gesture never opens a decision dialog and never destroys an earlier recording. A failure
 * that is still on screen is settled first, and audio that was not transcribed is set aside for its own chat.
 */
internal fun ConversationDictationController.requestFreshComposerStart(
    accountRef: String,
    groupIdHex: String,
    draft: TextFieldValue,
    replyToMessageIdHex: String?,
    outgoingTranslation: ConversationDictationTranslationChoice? = null,
    editingMessageId: String? = null,
): ConversationDictationComposerAccess {
    if (!targetAvailableOrFalse(accountRef, groupIdHex)) {
        return captureAccess(accountRef, groupIdHex).copy(
            phase = ConversationDictationComposerPhase.TargetUnavailable,
        )
    }
    val previousRevision = completionRevision(accountRef, groupIdHex)
    if (!settleCurrentFailure()) {
        // This chat cannot show what still blocks another one, so say where to look.
        (state as? Failed)?.takeUnless { it.target.matchesConversation(accountRef, groupIdHex) }?.let {
            onRecoveryElsewhere(it.target)
        }
    }
    // Settling the failure can bring a send back from beside the slot. This recording then waits its turn behind it.
    if (returnedSendInSlot && canQueueDictation(accountRef, groupIdHex)) {
        queueDictation(accountRef, groupIdHex, replyToMessageIdHex, outgoingTranslation, editingMessageId)
        val access = captureAccess(accountRef, groupIdHex)
        // A recording that was taken is a start that succeeded, as in requestComposerStart. One whose recorder did
        // not open is gone again, whatever the queue answered.
        val recording = recordsFor(accountRef, groupIdHex)
        return if (recording) access.copy(phase = ConversationDictationComposerPhase.Ready, failure = null) else access
    }
    val startingDraft =
        if (editingMessageId != null || completionRevision(accountRef, groupIdHex) != previousRevision) {
            runCatching { readOriginDraft(accountRef, groupIdHex, editingMessageId)?.value }.getOrNull()
        } else {
            draft
        }
    return startingDraft?.let { value ->
        requestComposerStart(
            accountRef,
            groupIdHex,
            value,
            replyToMessageIdHex,
            outgoingTranslation,
            editingMessageId,
        )
    } ?: captureAccess(accountRef, groupIdHex)
}

/** Whether a recording for this chat is open now, waiting in the queue or already in the session slot. */
private fun ConversationDictationController.recordsFor(
    accountRef: String,
    groupIdHex: String,
): Boolean =
    followUpRecordingFor(accountRef, groupIdHex) ||
        (captureInProgress && state.target?.matchesConversation(accountRef, groupIdHex) == true)

/** No queued restart: resolution only makes the next explicit Dictate gesture eligible. */
internal fun ConversationDictationController.requestComposerStart(
    accountRef: String,
    groupIdHex: String,
    draft: TextFieldValue,
    replyToMessageIdHex: String?,
    outgoingTranslation: ConversationDictationTranslationChoice? = null,
    editingMessageId: String? = null,
): ConversationDictationComposerAccess {
    expireRetainedRecoveryIfDue()
    val access = captureAccess(accountRef, groupIdHex)
    if (access.phase != ConversationDictationComposerPhase.Ready) return access
    val started =
        requestStart(accountRef, groupIdHex, draft, replyToMessageIdHex, outgoingTranslation, editingMessageId)
    val rejected = captureAccess(accountRef, groupIdHex)
    return when {
        started -> access
        rejected.phase == ConversationDictationComposerPhase.Ready ->
            rejected.copy(
                phase = ConversationDictationComposerPhase.Protected,
                // A chat whose earlier message is still being sent is only busy, nothing failed.
                failure = ConversationDictationFailure.Unknown.takeUnless { sendBesideSlotFor(accountRef, groupIdHex) },
            )
        else -> rejected
    }
}

/** A microphone that is still closing, or a delivery with unknown outcome, hides Retry although audio is kept. */
internal fun ConversationDictationController.failedComposerPhase(failed: Failed): ConversationDictationComposerPhase =
    when {
        foregroundMicrophoneRequired -> ConversationDictationComposerPhase.ClosingMicrophone
        failed.reason == ConversationDictationFailure.DeliveryUnknown || hasUnrecoveredTranscript ->
            ConversationDictationComposerPhase.Protected
        !recoveryTargetAvailable(failed.target) ->
            ConversationDictationComposerPhase.TargetUnavailable
        else ->
            when (runCatching(platform::callerAudioHasPending).getOrNull()) {
                null -> ConversationDictationComposerPhase.AudioStateUnavailable
                true -> ConversationDictationComposerPhase.RemainingAudio
                false -> ConversationDictationComposerPhase.Ready
            }
    }

/** The current failure when [access] shows exactly it and its recording still waits for Retry or Discard. */
internal fun ConversationDictationController.composerRecovery(access: ConversationDictationComposerAccess): Failed? {
    val owned =
        access.sessionId == state.sessionId &&
            access.actionGeneration == notificationActionGeneration &&
            access.phase == ConversationDictationComposerPhase.RemainingAudio
    val failed = (state as? ConversationDictationState.Failed)?.takeIf { owned }
    return failed?.takeIf {
        failedComposerPhase(it) == ConversationDictationComposerPhase.RemainingAudio
    }
}
