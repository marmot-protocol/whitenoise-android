package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue

/** True from the moment Send, Paste or a saved recovery starts delivering, so nothing involuntary redirects it. */
internal val ConversationDictationController.deliveryLaunched: Boolean
    get() = completion.dispatch.launched || deliveryInProgress || completion.intent.committed

/** True while a Send holds the captured draft, handed over or not, so teardown leaves its text to the send. */
internal val ConversationDictationController.sendHoldsDraft: Boolean
    get() = deliveryInProgress || completion.dispatch.holdsDraft

/**
 * A Send being prepared answers every completion tap itself until the handover. An explicit Paste takes the
 * text back, while a repeated Send, Done or the silence timer changes nothing about the send already chosen.
 */
internal fun ConversationDictationController.launchedSendTakesCompletion(
    mode: ConversationDictationDeliveryMode?,
    automatic: Boolean,
): Boolean {
    if (!completion.dispatch.launched || deliveryInProgress) return false
    val recalls = mode == ConversationDictationDeliveryMode.PasteIntoDraft && !automatic
    conversationDictationDiagnostic(
        "event=completion_action action=${mode?.name ?: "Done"} " +
            "source=${if (automatic) "automatic" else "explicit"} accepted=$recalls reason=send_prepared",
    )
    if (recalls) {
        finishTiming.tap(elapsedRealtime())
        recallSend(spoken = completion.transcript)
    }
    return true
}

/** Cancels the session; a Send that was not handed over first returns the draft it was given. */
internal fun ConversationDictationController.cancelOrRecallSend() {
    if (completion.dispatch.launched) recallSend(spoken = null) else cancelSession()
}

/**
 * Withdraws the send before its handover, then pastes [spoken] — the original transcript, never its
 * translation — or drops it when null. The draft Send was given returns first, so Paste lands exactly
 * where it would have without the Send.
 */
private fun ConversationDictationController.recallSend(spoken: String?) {
    val processing = state as? ConversationDictationState.Processing ?: return
    val (sessionId, target) = processing
    val claim = completion.dispatch.recall() ?: return
    conversationDictationDiagnostic("event=send_outcome outcome=recalled reserved=${claim.emptiedRevision != null}")
    completion.intent.choose(ConversationDictationDeliveryMode.PasteIntoDraft)
    val draftReturned = claim.emptiedRevision == null || returnCapturedDraft(sessionId, target, claim)
    when {
        !draftReturned -> writeOwedDraft(sessionId, target, claim, spoken)
        spoken == null -> cancelSession()
        else -> validateAndDeliverTranscript(sessionId, target, spoken)
    }
}

/** Puts the reserved draft back and shows it, or reports that newer text or a locked app is in the way. */
private fun ConversationDictationController.returnCapturedDraft(
    sessionId: Long,
    target: ConversationDictationTarget,
    claim: ConversationDictationDispatchClaim,
): Boolean {
    // An empty captured draft leaves nothing to return beside text typed since.
    val captured = claim.admissionTarget.capturedDraft
    val nothingOwed = captured.text.isBlank()
    val restored =
        restoreDraftAfterFailedDispatch(claim.admissionTarget, claim.emptiedRevision)
            ?: claim.emptiedRevision.takeIf { nothingOwed }
            ?: return false
    completion.draftRecovery.updateDispatch(sessionId, target, restoredRevision = restored)
    publishDraftRevision(target)
    return true
}

/**
 * Writes what the draft is still owed after text typed since, or as soon as the app unlocks. It goes through
 * the ordinary completed-draft write, so a refusal keeps the text recoverable instead of dropping it.
 */
private fun ConversationDictationController.writeOwedDraft(
    sessionId: Long,
    target: ConversationDictationTarget,
    claim: ConversationDictationDispatchClaim,
    spoken: String?,
) {
    val captured = claim.admissionTarget.capturedDraft
    // A saved recovery already placed the transcript in the draft that Send was given.
    val missing = spoken?.takeUnless { completion.draftRecovery.owns(sessionId, target) }.orEmpty()
    val owed =
        when (val merged = mergeConversationDictationTranscript(captured, captured, missing)) {
            is ConversationDictationMerge.Applied -> merged.value.text
            ConversationDictationMerge.NeedsAppendFallback ->
                appendConversationDictationTranscript(captured, missing).text
        }
    completion.draftRecovery.reset()
    val owedTarget =
        target.copy(
            capturedDraft = TextFieldValue(""),
            capturedDraftRevision = claim.emptiedRevision ?: target.capturedDraftRevision,
        )
    state = ConversationDictationState.Processing(sessionId, owedTarget)
    applyDraftPasteResult(
        sessionId = sessionId,
        target = owedTarget,
        transcript = owed,
        result = completion.paste(draftOperation(sessionId, owedTarget, owed)),
        logAccepted = true,
    )
}

/**
 * Whether a composer that stayed open still shows [captured] around whatever was typed since. Only an exact
 * match on both sides of the cursor counts, so uncertain text is added again rather than lost.
 */
internal fun draftStillHolds(
    captured: TextFieldValue,
    current: TextFieldValue,
): Boolean {
    val cursor = if (captured.selection.collapsed) captured.selection.start else captured.text.length
    val split = cursor.coerceIn(0, captured.text.length)
    val before = captured.text.substring(0, split)
    val start = current.text.indexOf(before)
    return captured.text.isNotBlank() &&
        start >= 0 &&
        current.text.indexOf(captured.text.substring(split), start + before.length) >= 0
}
