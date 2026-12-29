package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationFollowUpOwner.Phase

/**
 * A message that was handed over without a confirmation keeps the session slot for its warning. A recording for
 * another chat that can be transcribed now does not wait until someone has read that warning: the warning goes beside
 * the slot like a send that ended there, and shows again when the slot is free. Its words are in the draft already,
 * and nothing is sent again, because the warning comes back exactly as it was.
 */
@Suppress("ktlint:standard:function-signature") // One line would pass 120 columns.
internal fun ConversationDictationController.setUnconfirmedSendAside(
    failed: ConversationDictationState.Failed,
): Boolean {
    val sessionId = failed.sessionId
    val target = failed.target
    val key = ConversationDictationKey.from(target.accountRef, target.groupIdHex)
    // A recording for the warning's own chat still waits for it, so the chat's messages keep their order.
    val waiting = nextFollowUp(busy = key)?.takeIf { it.phase != Phase.Arming }
    if (waiting == null || !warnsOnly(failed)) return false
    conversationDictationDiagnostic("event=follow_up action=warning_stepped_aside for_session=${waiting.sessionId}")
    val delivery =
        ConversationDictationAsideDelivery(
            sessionId = sessionId,
            target = target,
            completion = completion,
            replyInvalidated = originReplyInvalidatedSessionId == sessionId,
            translationInvalidated = originTranslationInvalidatedSessionId == sessionId,
        )
    delivery.resume = {
        clearRecognitionSession(cancel = false)
        recoveryHandedToComposer = false
        state = failed
        notificationActionGeneration += 1L
    }
    asideDeliveries.add(delivery)
    completion = newCompletionOwner()
    clearRecognitionSession(cancel = false)
    resetTranscriptSession()
    state = ConversationDictationState.Idle
    promoteFollowUp(previousDelivered = true)
    return true
}

/** Whether [failed] is only the warning of an unconfirmed message: no audio, no recorder and no recovery is left. */
private fun ConversationDictationController.warnsOnly(failed: ConversationDictationState.Failed): Boolean =
    failed.reason == ConversationDictationFailure.DeliveryUnknown &&
        !foregroundMicrophoneRequired &&
        !recoveryHandedToComposer &&
        !draftTargetRemoved &&
        retainedAudioFailure == null &&
        !callerAudioHasPendingOr(true) &&
        !asideDeliveries.full &&
        !foregroundLease.releaseDeferred
