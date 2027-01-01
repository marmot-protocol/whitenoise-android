package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.MAX_SESSION_MILLIS
import dev.ipf.whitenoise.android.audio.ConversationDictationFollowUpOwner.Pending
import dev.ipf.whitenoise.android.audio.ConversationDictationFollowUpOwner.Phase

/** Cancel during the overlap discards only the newest recording, while that one owns the controls. */
internal fun ConversationDictationController.cancelFollowUp(): Boolean {
    if (controlledFollowUp == null) return false
    discardFollowUp()
    return true
}

/** Discards the newest recording. */
internal fun ConversationDictationController.discardFollowUp() {
    val pending = followUp.pending ?: return
    followUp.removeNewest()
    discardFollowUpCapture(pending)
    notificationActionGeneration += 1L
    conversationDictationDiagnostic("event=follow_up action=discarded queued=${followUp.queue.size}")
}

/** Discards every waiting recording that matches; text was never recognized from them. */
internal fun ConversationDictationController.discardFollowUps(
    reason: String,
    matches: (ConversationDictationFollowUpOwner.Pending) -> Boolean = { true },
) {
    val dropped = followUp.queue.filter(matches)
    if (dropped.isEmpty()) return
    followUp.queue = followUp.queue - dropped.toSet()
    if (followUp.queue.isEmpty()) followUp.resetChain()
    dropped.forEach { discardFollowUpCapture(it) }
    notificationActionGeneration += 1L
    conversationDictationDiagnostic(
        "event=follow_up action=discarded reason=$reason count=${dropped.size} queued=${followUp.queue.size}",
    )
}

/** A removed conversation loses its retained audio and every recording still waiting for it. */
internal fun ConversationDictationController.forgetConversationAudio(
    accountRef: String,
    groupIdHex: String,
) {
    discardParkedRecordings { it.belongsTo(accountRef, groupIdHex) }
    discardFollowUps("target_removed") { it.target.matchesConversation(accountRef, groupIdHex) }
    stopAsideDeliveriesFor(accountRef, groupIdHex)
}

/** An account that became unavailable loses its retained audio and waiting recordings in every chat. */
internal fun ConversationDictationController.forgetAccountAudio(accountRef: String) {
    discardParkedRecordings {
        it.failure.target.accountRef
            .equals(accountRef, ignoreCase = true)
    }
    discardFollowUps("account_unavailable") { it.target.accountRef.equals(accountRef, ignoreCase = true) }
    dropAsideDeliveriesOf(accountRef)
}

private fun ConversationDictationController.discardFollowUpCapture(pending: Pending) {
    followUp.discardsClosing += 1
    val closed: () -> Unit = {
        finishPlaybackInterruption(pending.sessionId)
        followUp.discardsClosing = (followUp.discardsClosing - 1).coerceAtLeast(0)
    }
    if (runCatching { platform.followUpCaptures()?.discardFollowUp(pending.sessionId, closed) }.getOrNull() != true) {
        closed()
    }
}

/**
 * Moves the oldest waiting recording into the free session slot once the previous session has left it.
 *
 * The draft is read now, after the previous text was written or sent, so the recording lands at the
 * cursor as it stands and in order without any transcript stitching. A recording whose chat still has a
 * send beside the slot waits for that message. When no recording can take the slot, such a send comes back to it.
 * Nothing takes the slot while the recorder of the session that left it is still closing: its service keeps the
 * microphone type until then, and [takeSlotAfterCaptureClosed] goes on once it is closed.
 */
@Suppress("ReturnCount")
internal fun ConversationDictationController.promoteFollowUp(previousDelivered: Boolean) {
    if (state !is ConversationDictationState.Idle || followUp.held) return
    if (followUp.queue.isEmpty()) return returnAsideDelivery()
    settleFinishedForFollowUps(previousDelivered)
    if (foregroundLease.releaseDeferred) return
    val pending = nextFollowUp() ?: return returnAsideDelivery()
    followUp.drainingKey = pending.key
    val queuedTarget = pending.target
    val draft = runCatching { readTargetDraft(queuedTarget) }.getOrNull()
    val sendBlocked = pending.key in followUp.undelivered || pending.sendNeedsDraftReview
    if (pending.phase == Phase.Arming) {
        dequeueFollowUp(pending)
        startUnopenedFollowUp(queuedTarget, draft)
        return
    }
    val target = draft?.let { promotedTarget(queuedTarget, it) }
    val adopted =
        target != null &&
            runCatching { platform.followUpCaptures()?.adoptFollowUp(pending.sessionId) }.getOrNull() == true
    dequeueFollowUp(pending)
    if (target == null || !adopted) {
        discardFollowUpCapture(pending)
        conversationDictationDiagnostic("event=follow_up action=discarded reason=promotion")
        // Its recording is lost; the next one in line is still independent of it.
        promoteFollowUp(previousDelivered = false)
        return
    }
    startPromotedFollowUp(pending, target, sendBlocked)
}

/** A Send chosen before a failed message restored its draft needs another confirmation. */
internal fun ConversationDictationController.holdSendsAfterDraftRestored(
    restoredSessionId: Long,
    target: ConversationDictationTarget,
) {
    val key = ConversationDictationKey.from(target.accountRef, target.groupIdHex)
    fun follows(
        sessionId: Long?,
        origin: ConversationDictationTarget?,
    ) = sessionId != null && sessionId > restoredSessionId &&
        origin?.matchesConversation(key.accountRef, key.groupIdHex) == true

    if (follows(state.sessionId, state.target) &&
        requestedDeliveryMode == ConversationDictationDeliveryMode.SendOnFinish &&
        !completion.dispatch.launched
    ) {
        completion.sendNeedsDraftReview = true
    }
    for (delivery in asideDeliveries.all) {
        if (delivery.sessionId > restoredSessionId && delivery.key == key && !delivery.completion.dispatch.launched) {
            delivery.completion.sendNeedsDraftReview = true
        }
    }
    followUp.queue = followUp.queue.map { pending ->
        if (pending.sessionId > restoredSessionId && pending.key == key &&
            pending.mode == ConversationDictationDeliveryMode.SendOnFinish
        ) {
            pending.copy(sendNeedsDraftReview = true)
        } else {
            pending
        }
    }
}

internal fun ConversationDictationController.clearConsumedFollowUpReply(target: ConversationDictationTarget) {
    val reply = target.replyToMessageIdHex ?: return
    val key = ConversationDictationKey.from(target.accountRef, target.groupIdHex)
    followUp.queue =
        followUp.queue.map { pending ->
            val queued = pending.target
            if (pending.key == key && queued.replyToMessageIdHex == reply) {
                pending.copy(target = queued.copy(replyToMessageIdHex = null))
            } else {
                pending
            }
        }
}

/** Takes [pending] out of the queue, which is not always its oldest recording. */
private fun ConversationDictationController.dequeueFollowUp(pending: Pending) {
    followUp.queue = followUp.queue - pending
    if (followUp.queue.isEmpty()) followUp.resetChain()
}

/** Makes an already adopted follow-up the current session, live if it still records and finishing if it is sealed. */
private fun ConversationDictationController.startPromotedFollowUp(
    pending: Pending,
    target: ConversationDictationTarget,
    sendBlocked: Boolean,
) {
    val sessionId = pending.sessionId
    clearMicrophoneRecovery()
    captureClosureGeneration += 1L
    notificationActionGeneration += 1L
    DictationDiagnostics.activeSession = sessionId
    DictationDiagnostics.record("event=session_started session=$sessionId mode=FollowUp phase=${pending.phase.name}")
    state = ConversationDictationState.Starting(sessionId, target)
    // A recorder that ended by itself reported that to nobody yet. The next request must recognize its audio, not fail.
    val cutShort = takeEndedRecorder(sessionId)
    // Without its reply the message is not the one the person meant to send either, so Send leaves it for review.
    if (target.replyChangedSince) followUp.blockedSendSessionId = sessionId
    if (pending.phase == Phase.Capturing && !cutShort) {
        // Still recording: from here this is an ordinary live session over the already open capture.
        followUp.promotedRecordingSessionId = sessionId
        foregroundMicrophoneRequired = true
        captureDeadlineElapsedMillis = elapsedRealtime() + MAX_SESSION_MILLIS
        armSessionTimeout(sessionId, MAX_SESSION_MILLIS, "capture") {
            if (inActiveRecognitionState) {
                stop()
            } else {
                failOrRetainTranscript(sessionId, target, ConversationDictationFailure.TimedOut)
            }
        }
    } else {
        // Sealed audio drains like a retained recording and never reopens the microphone.
        foregroundMicrophoneRequired = false
        val mode = pending.mode
        if (mode == ConversationDictationDeliveryMode.SendOnFinish && sendBlocked) {
            followUp.blockedSendSessionId = sessionId
        }
        completion.intent.choose(
            mode ?: ConversationDictationDeliveryMode.PasteIntoDraft,
            automatic = mode == null,
            lockGeneration = pending.translationLockGeneration,
        )
        finishRequested = true
        armCallerAudioDrainTimeout(sessionId, target)
        recognition.resetFailure()
        finishTiming.tap(elapsedRealtime())
    }
    startRecognition(sessionId, target)
}

/** A Send queued behind a dictation that did not deliver keeps its text for review instead of sending. */
internal fun ConversationDictationController.followUpSendBlocked(sessionId: Long): Boolean {
    if (followUp.blockedSendSessionId != sessionId) return false
    followUp.blockedSendSessionId = null
    conversationDictationDiagnostic("event=send_outcome outcome=retained reason=follow_up_previous_undelivered")
    return true
}
