package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.PROCESSING_TIMEOUT_MILLIS
import kotlinx.coroutines.launch

/** Keeps durable ownership while asynchronously validating the origin through MDK. */
@Suppress("ReturnCount")
internal fun ConversationDictationController.validateAndDeliverTranscript(
    sessionId: Long,
    target: ConversationDictationTarget,
    transcript: String,
) {
    completion.recordTranscript(transcript)
    // Decided before the membership check, which Paste into an open draft does not need.
    keepForEditedTranslation(target)
    val replyGone = completion.replyDeleted || replyMessageGone(target)
    val deletedReplySend = replyGone && requestedDeliveryMode == ConversationDictationDeliveryMode.SendOnFinish
    if (usesLocalDraftOnlyDelivery(target)) {
        val pasteTarget = if (replyGone) completion.draftRecovery.withoutReply(sessionId, target) else target
        conversationDictationDiagnostic(
            "event=target_validation phase=delivery result=Available source=draft_only",
        )
        deliverTranscript(sessionId, pasteTarget, transcript)
        return
    }
    if (deletedReplySend) {
        // The composer may close before the membership check or the recovery write finishes.
        completion.replyDeleted = true
        originReplyInvalidatedSessionId = sessionId
    }
    val validator = targetValidator
    val validationScope = targetValidationScope
    if (validator == null || validationScope == null) {
        conversationDictationDiagnostic(
            "event=target_validation phase=delivery result=" +
                "${ConversationDictationTargetValidation.Available.name} source=local",
        )
        if (deletedReplySend) {
            blockSend(sessionId, target, transcript)
        } else {
            deliverTranscript(sessionId, target, transcript)
        }
        return
    }
    if (completion.validation.validationInProgress(sessionId)) return
    // Recognition has produced its terminal result. Release the provider
    // and microphone immediately while the authoritative MDK membership
    // probe runs; session-id ownership still rejects replacement/stale work.
    clearRecognitionSession(cancel = false, releaseDurableSession = false)
    state = ConversationDictationState.Processing(sessionId, target)
    // The check belongs to this session, also once its Send has stepped aside and the slot has a new owner.
    val validating = completion.validation
    val request = validating.beginValidation(sessionId) ?: return
    validationScope.launch {
        val validation = validating.validate(PROCESSING_TIMEOUT_MILLIS, validator, target)
        if (!validating.finishValidation(request)) return@launch
        finishValidatedTranscript(sessionId, target, transcript, validation)
    }
    stepAsideForWaitingRecording()
}

/** A finished membership probe must still match the session and immutable send origin. */
internal fun ConversationDictationController.finishValidatedTranscript(
    sessionId: Long,
    target: ConversationDictationTarget,
    transcript: String,
    validation: ConversationDictationTargetValidation,
) {
    conversationDictationDiagnostic("event=target_validation phase=delivery result=${validation.name}")
    val aside = asideDeliveries.of(sessionId)
    if (aside != null || state.sessionId != sessionId || state !is ConversationDictationState.Processing) {
        aside?.let { finishAsideValidation(it, transcript, validation) }
        return
    }
    val localValidation = completedTargetValidation(target)
    if (validation == ConversationDictationTargetValidation.DefinitelyRemoved ||
        completedTargetValidation(target, includeReply = false) ==
        ConversationDictationTargetValidation.DefinitelyRemoved
    ) {
        draftTargetRemoved = true
    }
    if (
        validation != ConversationDictationTargetValidation.Available ||
        localValidation != ConversationDictationTargetValidation.Available
    ) {
        if (validation == ConversationDictationTargetValidation.Available) {
            conversationDictationDiagnostic(
                "event=target_validation phase=delivery result=${localValidation.name} source=local",
            )
        }
        fail(
            sessionId,
            target,
            ConversationDictationFailure.Unknown,
            retainedTranscript = transcript,
        )
        return
    }
    deliverTranscript(sessionId, target, transcript)
}

/** Checks a deleted reply's chat before resuming the pending draft recovery. */
@Suppress("ReturnCount")
internal fun ConversationDictationController.validateDeletedReplyRecovery(
    sessionId: Long,
    target: ConversationDictationTarget,
    recoveryTranscript: String? = null,
    resumeRecovery: () -> Unit,
): Boolean {
    val validator = targetValidator ?: return false
    val scope = targetValidationScope ?: return false
    val hasRecovery =
        accumulatedTranscript.isNotBlank() || recognition.hasUnresolvedSplitAudio || !recoveryTranscript.isNullOrBlank()
    if (!finishRequested || !hasRecovery) return false
    val detachedReplyDeleted = state.target == target && completion.detachedReplyDeleted
    if (!detachedReplyDeleted && !replyMessageGone(target)) return false
    val validation = completion.validation
    val token = validation.beginValidation(sessionId, recoveryTranscript) ?: return true
    completion.replyDeleted = true
    cancelPendingRestart()
    recognitionDeadlines.clearSession()
    clearRecognitionGeneration(cancel = false)
    state = ConversationDictationState.Processing(sessionId, target)
    scope.launch {
        val result = validation.validate(PROCESSING_TIMEOUT_MILLIS, validator, target)
        if (!validation.finishValidation(token) || state.sessionId != sessionId) return@launch
        if (result == ConversationDictationTargetValidation.DefinitelyRemoved) {
            onTargetRemoved(target.accountRef, target.groupIdHex, recoveryTranscript)
        } else {
            resumeRecovery()
        }
    }
    return true
}

/** Chooses the unsaved words to keep when the recording's chat is removed. */
internal fun ConversationDictationController.transcriptOnTargetRemoval(
    current: ConversationDictationState,
    recoveryTranscript: String?,
): String {
    val pendingWords = recoveryTranscript ?: completion.validation.recoveryWords(current.sessionId)
    return (current as? ConversationDictationState.Failed)
        ?.retainedTranscript
        .orEmpty()
        .ifBlank { pendingWords.orEmpty().trim() }
        .ifBlank { accumulatedTranscript.trim().ifBlank { completion.transcript.trim() } }
}

/** An explicit in-app Paste is local-only, so a transient MDK membership read must not block it. */
internal fun ConversationDictationController.usesLocalDraftOnlyDelivery(target: ConversationDictationTarget): Boolean =
    target.mode == ConversationDictationMode.InApp &&
        requestedDeliveryMode == ConversationDictationDeliveryMode.PasteIntoDraft

/** Releases durable ownership and publishes a completion revision for the origin composer. */
internal fun ConversationDictationController.complete(
    target: ConversationDictationTarget,
    delivered: Boolean = true,
) {
    conversationDictationDiagnostic("event=session_finished outcome=completed")
    completion.dispatch.finishDispatch()
    val sessionId = state.sessionId
    val interruption = unresolvedRecognitionFailure?.takeIf { it == ConversationDictationFailure.Interrupted }
    val failure = retainedAudioFailure ?: interruption
    val transcript = completion.transcript.ifBlank { accumulatedTranscript }.trim()
    val retainsAudio = failure != null && runCatching(platform::callerAudioHasPending).getOrDefault(true)
    val retainsFailure = retainsAudio || interruption != null
    if (sessionId != null && failure != null && retainsFailure) {
        if (requestedDeliveryMode == ConversationDictationDeliveryMode.SendOnFinish) {
            completion.draftRecovery.consumeSubmittedTranscript(sessionId, target, transcript)
        }
        // The draft write already succeeded. Publish its interruption notice without a second recovery write.
        clearRecognitionSession(cancel = false, releaseDurableSession = !retainsAudio)
        recoveryHandedToComposer = true
        completion.dispatch.clearDispatchOwnership()
        completion.intent.reset()
        completion.intent.choose(ConversationDictationDeliveryMode.PasteIntoDraft)
        val failed =
            ConversationDictationState.Failed(
                sessionId,
                target,
                failure,
                retainedTranscript = transcript,
                recognitionIncomplete = true,
                draftRecovered = true,
            )
        publishDraftRevision(target)
        state = failed
        notificationActionGeneration += 1L
        protectRetainedRecovery(failed)
        return
    }
    retainedAudioFailure = null
    val sent = requestedDeliveryMode == ConversationDictationDeliveryMode.SendOnFinish
    clearRecognitionSession(cancel = false)
    completion.draftRecovery.reset()
    resetTranscriptSession()
    publishDraftRevision(target)
    state = ConversationDictationState.Idle
    if (sent && delivered) clearConsumedFollowUpReply(target)
    promoteFollowUp(previousDelivered = delivered)
}

/** Saves text locally even when reply or network validation prevents sending. */
internal fun ConversationDictationController.recoverRecognizedDraft(
    sessionId: Long,
    target: ConversationDictationTarget,
    transcript: String?,
    options: ConversationDictationDraftRecovery.Options = ConversationDictationDraftRecovery.Options(),
): Boolean = recoverRecognizedDraftResult(sessionId, target, transcript, options).draftRecovered

/**
 * Puts recognized text of [sessionId] into its target and reports what was recovered. The session has the slot, or its
 * Send went on beside the slot and ended there.
 */
@Suppress("ReturnCount")
internal fun ConversationDictationController.recoverRecognizedDraftResult(
    sessionId: Long,
    target: ConversationDictationTarget,
    transcript: String?,
    options: ConversationDictationDraftRecovery.Options = ConversationDictationDraftRecovery.Options(),
): ConversationDictationDraftRecovery.Result {
    val removed = deliveryTargetRemoved(sessionId)
    if (transcript.isNullOrBlank() || removed || !ownsDelivery(sessionId)) {
        return ConversationDictationDraftRecovery.Result.Unavailable
    }
    val available =
        completedTargetValidation(target, includeReply = false, removed = removed) !=
            ConversationDictationTargetValidation.DefinitelyRemoved
    val result =
        if (available) {
            completionOf(sessionId).draftRecovery.recoverWithResult(
                sessionId,
                target,
                transcript,
                options,
            )
        } else {
            ConversationDictationDraftRecovery.Result.Unavailable
        }
    if (!ownsDelivery(sessionId)) return ConversationDictationDraftRecovery.Result.Unavailable
    val published = result == ConversationDictationDraftRecovery.Result.Written
    if (published) {
        publishDraftRevision(target)
    }
    val recovered = result.draftRecovered
    conversationDictationDiagnostic(
        "event=paste_write outcome=${if (recovered) "accepted" else "retained"} " +
            "source=latest_draft published=$published",
    )
    return result
}

private const val DICTATION_LEADING_PUNCTUATION = ".,!?;:%)]}。、，！？；：％）］｝】》〉」』؟،؛"

/** Joins provider-final segments without corrupting provider-supplied punctuation. */
internal fun appendConversationDictationSegment(
    accumulated: String,
    segment: String,
): String {
    val current = accumulated.trimEnd()
    val next = segment.trim()
    return when {
        next.isEmpty() -> current
        current.isEmpty() -> next
        else -> current + (if (next.first() in DICTATION_LEADING_PUNCTUATION) "" else " ") + next
    }
}

/** Builds the immutable, conditionally committed request for opt-in send-on-finish delivery. */
internal fun conversationDictationSendRequest(
    target: ConversationDictationTarget,
    transcript: String,
): ConversationDictationSendRequest? =
    (
        mergeConversationDictationTranscript(target.capturedDraft, target.capturedDraft, transcript)
            as? ConversationDictationMerge.Applied
    )?.value
        ?.text
        ?.trim()
        ?.takeIf(String::isNotBlank)
        ?.let { text ->
            ConversationDictationSendRequest(
                accountRef = target.accountRef,
                groupIdHex = target.groupIdHex,
                replyToMessageIdHex = target.replyToMessageIdHex,
                expectedDraftRevision = target.capturedDraftRevision,
                expectedDraftText = target.capturedDraft.text,
                payload = text,
            )
        }
