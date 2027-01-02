package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.PROCESSING_TIMEOUT_MILLIS

/** Applies the captured paste-or-send policy after authoritative origin validation. */
internal fun ConversationDictationController.deliverTranscript(
    sessionId: Long,
    target: ConversationDictationTarget,
    transcript: String,
) {
    if (leaveDeletedEdit(target)) return
    keepForEditedTranslation(target)
    // A pressed Paste or Send sets this, and so does the silence timer from the choice stored
    // for automatic completion. Everything else — restoration, a target captured before that
    // setting existed — pastes into the draft rather than sending on its own.
    val deliveryMode = requestedDeliveryMode ?: ConversationDictationDeliveryMode.PasteIntoDraft
    finishTiming.transcriptReady(elapsedRealtime(), deliveryMode)?.let { conversationDictationDiagnostic(it) }
    if (deliveryMode == ConversationDictationDeliveryMode.SendOnFinish) {
        if (followUpSendBlocked(sessionId)) {
            fail(sessionId, target, ConversationDictationFailure.SendBlocked, retainedTranscript = transcript)
        } else {
            // Preparing a send is not final: Paste and Cancel stay available until its handover commits it.
            sendTranscriptOnFinish(sessionId, target, transcript)
        }
        return
    }
    completion.intent.commit()
    if (completion.draftRecovery.owns(sessionId, target)) {
        completeRecoveredPaste(sessionId, target, transcript)
        return
    }
    applyDraftPasteResult(
        sessionId = sessionId,
        target = target,
        transcript = transcript,
        result = completion.paste(draftOperation(sessionId, target, transcript)),
        logAccepted = true,
    )
}

/** An already recovered insertion is replaced once and completes only after its fenced write succeeds. */
internal fun ConversationDictationController.completeRecoveredPaste(
    sessionId: Long,
    target: ConversationDictationTarget,
    transcript: String,
    failure: ConversationDictationFailure = ConversationDictationFailure.Unknown,
) {
    if (leaveDeletedEdit(target)) return
    when (recoverRecognizedDraftResult(sessionId, target, transcript)) {
        ConversationDictationDraftRecovery.Result.Written,
        ConversationDictationDraftRecovery.Result.AlreadyPresent,
        ConversationDictationDraftRecovery.Result.Superseded,
        -> if (state.sessionId == sessionId) complete(target)
        ConversationDictationDraftRecovery.Result.Unavailable ->
            fail(sessionId, target, failure, retainedTranscript = transcript)
    }
}

/**
 * Sends the composer as it stands at finish: edits, pastes and staged attachments made while the user
 * was speaking go out with the transcript, which lands exactly where Paste would have put it. The
 * dispatch stays conditional on that snapshot, so a later edit still retains everything in the draft.
 * A Send that stepped aside during its membership check starts here beside the session slot.
 */
internal fun ConversationDictationController.sendTranscriptOnFinish(
    sessionId: Long,
    target: ConversationDictationTarget,
    transcript: String,
) {
    val owner = completionOf(sessionId)
    // A saved recovery already holds the transcript in the draft, so the composer is the whole payload.
    val recovered = owner.draftRecovery.owns(sessionId, target)
    val recoveryHeld =
        !recovered ||
            recoverRecognizedDraftResult(sessionId, target, transcript) !=
            ConversationDictationDraftRecovery.Result.Unavailable
    val admission = owner.draftRecovery.sendTarget(sessionId, target, honorEdits = true)
    val current = runCatching { readDraft(target.accountRef, target.groupIdHex) }.getOrNull()
    val sendTarget =
        when {
            current == null || admission == null || !recoveryHeld -> null
            recovered -> admission.takeIf { it.capturedDraftRevision == current.revision }
            else -> target.rebasedOnto(current)
        }
    if (sendTarget == null) {
        val reason = if (current == null) "draft_unreadable" else "recovery_superseded"
        conversationDictationDiagnostic("event=send_outcome outcome=retained reason=$reason")
        blockSend(sessionId, target, transcript)
        return
    }
    if (!recovered && sendTarget != target) {
        conversationDictationDiagnostic("event=send_admission source=edited_draft")
    }
    val sendRequest = conversationDictationSendRequest(sendTarget, if (recovered) "" else transcript)
    val scope = targetValidationScope
    if (sendRequest == null || scope == null) {
        conversationDictationDiagnostic("event=send_outcome outcome=retained reason=dispatch_unavailable")
        blockSend(sessionId, target, transcript)
        return
    }
    showSendInSlot(sessionId, target)
    launchGuardedDispatch(sessionId, target, transcript, sendRequest, sendTarget)
    stepAsideForWaitingRecording()
}

/** A Send in the session slot releases its recognizer and shows as processing. One beside the slot has neither. */
private fun ConversationDictationController.showSendInSlot(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    if (asideDeliveries.of(sessionId) != null) return
    clearRecognitionSession(cancel = false, releaseDurableSession = false)
    state = ConversationDictationState.Processing(sessionId, target)
}

/**
 * The completion owner claims and dispatches one immutable send for this origin. Its callbacks find the session where
 * it is when they run, in the session slot or beside it, so a Send that steps aside or comes back keeps its claim.
 */
internal fun ConversationDictationController.launchGuardedDispatch(
    sessionId: Long,
    target: ConversationDictationTarget,
    transcript: String,
    sendRequest: ConversationDictationSendRequest,
    admissionTarget: ConversationDictationTarget,
) {
    val owner = completionOf(sessionId)
    owner.dispatch.launchDispatch(
        scope = requireNotNull(targetValidationScope),
        context =
            ConversationDictationCompletionDispatchOwner.DispatchContext(
                sessionId,
                target,
                sendRequest,
                admissionTarget,
            ),
        transport =
            ConversationDictationCompletionDispatchOwner.Transport(
                timeoutMillis = PROCESSING_TIMEOUT_MILLIS,
                prepare = { request -> prepareOutgoingTranslation(sessionId, request, target) },
            ),
        callbacks =
            ConversationDictationCompletionDispatchOwner.DispatchCallbacks(
                guards =
                    ConversationDictationCompletionDispatchOwner.DispatchGuards(
                        currentSessionId = { sessionId.takeIf { ownsDelivery(it) } },
                        processing = { sendUnderWay(sessionId) },
                        emptyDraft = this::emptyDraftForDispatch,
                        keepText = { draft, text ->
                            val source = TextFieldValue(text, TextRange(text.length))
                            writeDraft(draft.accountRef, draft.groupIdHex, draft.capturedDraftRevision, source)
                        },
                        restoreDraft = this::restoreDraftAfterFailedDispatch,
                    ),
                outcomes =
                    ConversationDictationCompletionDispatchOwner.DispatchOutcomes(
                        onHandedOver = {
                            conversationDictationDiagnostic("event=send_outcome outcome=handed_over")
                            owner.intent.commit()
                        },
                        onPending = {
                            conversationDictationDiagnostic("event=send_outcome outcome=pending_visible")
                            val key = ConversationDictationKey.from(target.accountRef, target.groupIdHex)
                            pendingSendRevisions[key] = (pendingSendRevisions[key] ?: 0) + 1
                            completeDelivery(sessionId, target)
                        },
                        onSeparateNotice = { completeDelivery(sessionId, target, delivered = false) },
                        onAccepted = { claim ->
                            conversationDictationDiagnostic("event=send_outcome outcome=accepted")
                            if (claim.emptiedRevision == null) emptyDraftForDispatch(admissionTarget)
                            completeDelivery(sessionId, target)
                        },
                        onRetained = { claim, accepted ->
                            val reason = if (accepted == null) "timeout_or_interrupted" else "not_confirmed"
                            conversationDictationDiagnostic("event=send_outcome outcome=retained reason=$reason")
                            retainFailedDispatchDraft(sessionId, target, admissionTarget, transcript, claim)
                        },
                    ),
            ),
    )
}

/**
 * Translate the complete source under the translator's own deadline, then admit the existing
 * origin-fenced dispatch. The handoff deadline starts with that dispatch, which rechecks the choice.
 * If the user leaves the conversation or the app before or during translation, falls back to [detachedTranslation]
 * while failing closed on any explicit choice invalidation or mounted composer mismatch. Behind another app the
 * composer stays mounted with its choice but may not translate, so only its choice counts there.
 */
@Suppress("ReturnCount", "CyclomaticComplexMethod")
private suspend fun ConversationDictationController.prepareOutgoingTranslation(
    sessionId: Long,
    request: ConversationDictationSendRequest,
    target: ConversationDictationTarget,
): ConversationDictationSend? {
    if (replyInvalidatedFor(sessionId)) return null
    val choice = target.outgoingTranslation ?: return sendTranscriptIfOriginUnchanged
    if (translationInvalidatedFor(sessionId)) return null
    val mountedBinding = composerTranslationBinding?.takeIf { it.matches(target) }
    if (mountedBinding != null) {
        if (!mountedBinding.keeps(choice)) return null
        if (mountedBinding.resolve()?.currentEpoch() != null) {
            return prepareMountedOutgoingTranslation(sessionId, mountedBinding, request, target, choice)
        }
    }
    val detached = detachedTranslation(target, choice)?.takeIf { it.choice == choice }
    val epoch = detached?.currentEpoch()
    val outgoing = detached?.takeIf { epoch != null }?.translate(request.payload)
    return if (outgoing.isNullOrBlank()) {
        null
    } else {
        { admitted ->
            val stillValid = !translationInvalidatedFor(sessionId) && !replyInvalidatedFor(sessionId)
            val remounted = composerTranslationBinding?.takeIf { it.matches(target) }
            val remountedMatches = remounted == null || remounted.keeps(choice)
            stillValid &&
                remountedMatches &&
                detached?.currentEpoch() == epoch &&
                sendTranscriptIfOriginUnchanged(admitted.translated(outgoing))
        }
    }
}

/**
 * Translates an outgoing transcript through the mounted composer binding while capturing a runtime-generation fence so
 * a mounted-to-detached transition still fails closed on runtime reset, lock, account switch, or remounted change.
 * Leaving the app ends the composer's own permission to translate, which that same fence then stands in for.
 */
private suspend fun ConversationDictationController.prepareMountedOutgoingTranslation(
    sessionId: Long,
    mountedBinding: ConversationDictationTranslationBinding,
    request: ConversationDictationSendRequest,
    target: ConversationDictationTarget,
    choice: ConversationDictationTranslationChoice,
): ConversationDictationSend? {
    val translation = mountedBinding.resolve()?.takeIf { it.choice == choice }
    val epoch = translation?.currentEpoch()
    val detachedFence = detachedTranslation(target, choice)
    val detachedEpoch = detachedFence?.currentEpoch()
    val outgoing = translation?.takeIf { epoch != null }?.translate(request.payload)
    return if (outgoing.isNullOrBlank()) {
        null
    } else {
        { admitted ->
            val stillValid = !translationInvalidatedFor(sessionId) && !replyInvalidatedFor(sessionId)
            val currentBinding = composerTranslationBinding
            val detachedStillCurrent = detachedEpoch != null && detachedFence.currentEpoch() == detachedEpoch
            val allowed =
                when {
                    !stillValid -> false
                    currentBinding === mountedBinding ->
                        translation?.currentEpoch() == epoch || (mountedBinding.keeps(choice) && detachedStillCurrent)
                    currentBinding?.matches(target) != true -> detachedStillCurrent
                    else -> {
                        val remountedCurrent =
                            currentBinding.resolve()?.takeIf { it.choice == choice }?.currentEpoch() != null
                        remountedCurrent && (detachedEpoch == null || detachedStillCurrent)
                    }
                }
            allowed && sendTranscriptIfOriginUnchanged(admitted.translated(outgoing))
        }
    }
}

/**
 * Our own clear/restore updates its fence; another writer never becomes the retry payload. A Send beside the session
 * slot gives its draft back and saves its words here as well, and only the failure itself waits for the slot.
 */
internal fun ConversationDictationController.retainFailedDispatchDraft(
    sessionId: Long,
    target: ConversationDictationTarget,
    admissionTarget: ConversationDictationTarget,
    transcript: String,
    claim: ConversationDictationDispatchClaim,
) {
    claim.restoredRevision =
        restoreDraftAfterFailedDispatch(admissionTarget, claim.emptiedRevision) ?: claim.restoredRevision
    val owner = completionOf(sessionId)
    val hadRecovery = owner.draftRecovery.owns(sessionId, target)
    owner.draftRecovery.updateDispatch(sessionId, target, restoredRevision = claim.restoredRevision)
    // Without a saved receipt the admitted snapshot is the origin, so recovery keeps edits made while speaking.
    val failedTarget = if (hadRecovery) target else claim.recoveredTarget(admissionTarget)
    val removed = deliveryTargetRemoved(sessionId)
    if (!removed &&
        completedTargetValidation(target, includeReply = false, removed = removed) !=
        ConversationDictationTargetValidation.DefinitelyRemoved
    ) {
        recoverRecognizedDraft(
            sessionId,
            failedTarget,
            transcript,
            options =
                ConversationDictationDraftRecovery.Options(
                    restoreCapturedPrefix = claim.emptiedRevision != null && claim.restoredRevision == null,
                    ownedEmptyRevision = claim.emptiedRevision,
                ),
        )
    }
    val retain = { retainUndeliveredTranscript(sessionId, failedTarget, transcript) }
    if (!settleAsideDelivery(sessionId, retain)) retain()
}

/**
 * Empties the composer in the frame the pending row appears, so the outgoing bubble and the
 * composer never show the same captured text at once. The write is conditional on the captured
 * revision, and its own new revision is what [restoreDraftAfterFailedDispatch] needs to put the
 * text back, so a newer user edit during the send keeps both the edit and its geometry.
 */
internal fun ConversationDictationController.emptyDraftForDispatch(target: ConversationDictationTarget): Long? =
    runCatching {
        writeDraft(target.accountRef, target.groupIdHex, target.capturedDraftRevision, TextFieldValue(""))
    }.getOrNull()

/**
 * Puts the captured text back only while the composer still holds this dispatch's empty draft. A composer that
 * stayed open keeps showing that text and saves it again with the next keystroke, so it needs no second copy.
 */
internal fun ConversationDictationController.restoreDraftAfterFailedDispatch(
    target: ConversationDictationTarget,
    emptiedRevision: Long?,
): Long? {
    val revision = emptiedRevision ?: return null
    return runCatching {
        val current = readDraft(target.accountRef, target.groupIdHex)
        if (current != null && current.revision != revision && draftStillHolds(target.capturedDraft, current.value)) {
            current.revision
        } else {
            writeDraft(target.accountRef, target.groupIdHex, revision, target.capturedDraft)
        }
    }.getOrNull()
}

internal fun ConversationDictationController.retainUndeliveredTranscript(
    sessionId: Long,
    target: ConversationDictationTarget,
    transcript: String,
) {
    if (completion.dispatch.dispatchedSessionId == sessionId) {
        conversationDictationDiagnostic("event=send_outcome outcome=retained reason=delivery_unknown")
        val recovered = recoverRecognizedDraft(sessionId, target, transcript)
        if (state.sessionId != sessionId) return
        val retainsAudio =
            retainedAudioFailure != null && runCatching(platform::callerAudioHasPending).getOrDefault(true)
        clearRecognitionSession(cancel = false, releaseDurableSession = !retainsAudio)
        if (!retainsAudio) resetTranscriptSession()
        recoveryHandedToComposer = false
        state =
            ConversationDictationState.Failed(
                sessionId = sessionId,
                target = target,
                reason = ConversationDictationFailure.DeliveryUnknown,
                retainedTranscript = transcript,
                draftRecovered = recovered,
            )
        notificationActionGeneration += 1L
        if (retainsAudio) protectRetainedRecovery(state as ConversationDictationState.Failed)
    } else {
        conversationDictationDiagnostic("event=send_outcome outcome=retained reason=not_dispatched")
        fail(sessionId, target, ConversationDictationFailure.SendBlocked, retainedTranscript = transcript)
    }
}
