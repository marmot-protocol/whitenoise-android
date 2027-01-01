package dev.ipf.whitenoise.android.audio

/** One logical capture owns one absolute budget across fresh recognition and service identities. */
internal fun ConversationDictationController.captureDeadlineReached(): Boolean {
    val deadline = captureDeadlineElapsedMillis ?: return false
    return elapsedRealtime() >= deadline
}

/** An external Activity or useful transcript keeps its original gesture owner. */
internal fun ConversationDictationController.rejectsExistingSession(
    accountRef: String,
    groupIdHex: String,
    mode: ConversationDictationMode,
): Boolean {
    val unavailableReason =
        when {
            followUp.pending != null -> "follow_up_pending"
            state is ConversationDictationState.ProviderActivityActive -> "provider_activity_active"
            else -> null
        }
    if (unavailableReason != null) {
        conversationDictationDiagnostic("event=request_start accepted=false reason=$unavailableReason")
        return true
    }
    val retainsTranscript =
        accumulatedTranscript.isNotBlank() ||
            completion.transcript.isNotBlank() ||
            (state as? ConversationDictationState.Failed)?.retainedTranscript?.isNotBlank() == true
    val rejected = blocksNewRequest && (hasSameTarget(accountRef, groupIdHex, mode) || retainsTranscript)
    if (rejected) {
        val reason = if (retainsTranscript) "transcript_pending" else "session_active"
        conversationDictationDiagnostic("event=request_start accepted=false reason=$reason")
    }
    return rejected
}

/** Capture closing and an unavailable target both reject a gesture before changing its owner. */
internal fun ConversationDictationController.canBeginCapture(
    accountRef: String,
    groupIdHex: String,
    editingMessageId: String? = null,
): Boolean {
    val reason =
        when {
            foregroundLease.releaseDeferred ||
                (state is ConversationDictationState.Failed && foregroundMicrophoneRequired) -> "capture_closing"
            state is ConversationDictationState.Failed && callerAudioHasPendingOr(true) -> "retained_audio"
            hasUnrecoveredTranscript -> "unsaved_transcript"
            (state as? ConversationDictationState.Failed)?.reason == ConversationDictationFailure.DeliveryUnknown ->
                "delivery_unknown"
            // Its earlier message is still on its way beside the slot, and has to arrive first.
            sendBesideSlotFor(accountRef, groupIdHex) -> "delivery_in_progress"
            !targetAvailable(accountRef, groupIdHex) -> "target_unavailable"
            editingMessageId != null && readOriginDraft(accountRef, groupIdHex, editingMessageId) == null ->
                "edit_unavailable"
            else -> null
        }
    if (reason == null) return true
    conversationDictationDiagnostic("event=request_start accepted=false reason=$reason")
    return false
}

/** A new gesture cannot inherit capture closure or notification actions from its predecessor. */
internal fun ConversationDictationController.beginCaptureOwnership(): Boolean {
    // An explicit replacement can begin teardown after the initial gesture preflight passed.
    if (foregroundLease.releaseDeferred) {
        cancelSession()
        return false
    }
    captureClosureGeneration += 1L
    platform.beginCaptureSession()
    foregroundMicrophoneRequired = true
    notificationActionGeneration += 1L
    return true
}

/** Whether a duplicate request points at the current conversation and recognition mode. */
internal fun ConversationDictationController.hasSameTarget(
    accountRef: String,
    groupIdHex: String,
    mode: ConversationDictationMode,
): Boolean =
    state.target?.let { target ->
        target.matchesConversation(accountRef, groupIdHex) &&
            target.mode == mode
    } == true

/**
 * A completed transcript treats a failed local check as indeterminate, never as permission to erase text. A chat that
 * was [removed] stays removed, because its account alone says nothing about it. A send beside the session slot passes
 * what it knows about its own chat. Text of a recording that gave up its reply may join any draft of its chat, but a
 * Send still needs the composer without a reply.
 */
internal fun ConversationDictationController.completedTargetValidation(
    target: ConversationDictationTarget,
    includeReply: Boolean = true,
    removed: Boolean = draftTargetRemoved,
): ConversationDictationTargetValidation {
    if (removed) return ConversationDictationTargetValidation.DefinitelyRemoved
    return try {
        val sends = requestedDeliveryMode == ConversationDictationDeliveryMode.SendOnFinish
        val available =
            if (includeReply && (sends || !target.replyChangedSince)) {
                targetAvailable(target, allowDetachedReply = sends)
            } else {
                targetAvailable(target.accountRef, target.groupIdHex)
            }
        if (available) {
            ConversationDictationTargetValidation.Available
        } else {
            ConversationDictationTargetValidation.DefinitelyRemoved
        }
    } catch (_: RuntimeException) {
        ConversationDictationTargetValidation.Indeterminate
    }
}

/**
 * Returns a [ConversationDictationState.DisclosureRequired] gate when the resolved provider is not
 * verified Offline Speech to Text and has not yet been disclosed for its `(packageName, signerSha256)`.
 */
internal fun ConversationDictationController.pendingDisclosureForCurrentProvider(
    sessionId: Long,
    target: ConversationDictationTarget,
    isAccepted: (DictationDisclosureIdentity?) -> Boolean,
): ConversationDictationState.DisclosureRequired? {
    // Verified Offline Speech to Text recognizes on this device, so there is nothing to disclose.
    if (platform.isVerifiedOfflineSpeechProvider()) return null
    val identity =
        DictationDisclosureIdentity.of(
            runCatching(platform::speechProviderPackage).getOrNull(),
            runCatching(platform::speechProviderSignerSha256).getOrNull(),
        )
    return if (isAccepted(identity)) {
        null
    } else {
        ConversationDictationState.DisclosureRequired(sessionId, target, disclosureIdentity = identity)
    }
}

/** Accept only the disclosure still owned by the current gesture. */
internal fun ConversationDictationController.acceptPendingDisclosure(
    expected: ConversationDictationState.DisclosureRequired?,
    markDisclosureAccepted: (DictationDisclosureIdentity?) -> Unit,
    markOfflineDisclosureAccepted: () -> Unit,
) {
    val pending = expected ?: return
    if (state !== pending) return
    if (abortUnavailableFreshReplyRetry(pending.sessionId, pending.target)) return
    if (pending.usesOfflineSpeechToText) {
        markOfflineDisclosureAccepted()
    } else {
        markDisclosureAccepted(pending.disclosureIdentity)
    }
    startTarget(pending.sessionId, pending.target)
}
