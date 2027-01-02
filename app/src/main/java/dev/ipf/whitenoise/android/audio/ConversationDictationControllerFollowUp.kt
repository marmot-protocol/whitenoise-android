package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationFollowUpOwner.Companion.MAX_QUEUED
import dev.ipf.whitenoise.android.audio.ConversationDictationFollowUpOwner.Phase

/**
 * The waiting recording that the controls show and that Cancel, Paste and Send act on: the newest one, as long as it
 * was started after the dictation in the session slot. A recording that waits for an earlier message of its own chat
 * can be older than the slot's dictation, which went ahead of it. The controls then belong to the slot's dictation.
 */
internal val ConversationDictationController.controlledFollowUp: ConversationDictationFollowUpOwner.Pending?
    get() = followUp.pending?.takeIf { pending -> state.sessionId?.let { pending.sessionId > it } != false }

/** True while a follow-up that owns the controls exists beside a dictation that is still being transcribed. */
internal val ConversationDictationController.followUpAwaitingPrevious: Boolean
    get() = controlledFollowUp != null && inActiveRecognitionState

/** Whether the follow-up that owns the controls still records, or null when the slot's dictation owns them. */
internal val ConversationDictationController.followUpAcceptsCompletion: Boolean?
    get() = controlledFollowUp?.let { it.phase == Phase.Capturing }

/** The session a Dictate gesture started; a waiting recording keeps its id when it is promoted. */
internal val ConversationDictationController.gestureSessionId: Long?
    get() = followUp.pending?.takeIf { it.phase != Phase.Sealed }?.sessionId ?: state.sessionId

/** Whether this conversation's waiting recording is open, so a held Dictate gesture can still finish it. */
internal fun ConversationDictationController.followUpRecordingFor(
    accountRef: String,
    groupIdHex: String,
): Boolean =
    followUp.pending?.let { pending ->
        pending.phase != Phase.Sealed && pending.target.matchesConversation(accountRef, groupIdHex)
    } == true

/** The active dictation's conversation; Continue records into it. */
internal val ConversationDictationController.continueTarget: ConversationDictationTarget?
    get() = state.target

/**
 * Whether another recording may start while this one is still being transcribed.
 *
 * Only app-owned capture qualifies: a provider that records for itself gives White Noise no audio
 * to hold back until the speech service is free again.
 */
internal val ConversationDictationController.canContinueDictation: Boolean
    get() = continueTarget?.let { canQueueDictation(it.accountRef, it.groupIdHex) } == true

/** Whether the current session has app-owned audio that can support a follow-up. */
internal val ConversationDictationController.supportsFollowUpCapture: Boolean
    get() = runCatching(platform::followUpCaptureSupported).getOrDefault(false)

/**
 * Whether a recording for this conversation may wait behind the dictations already in progress. Not for a chat whose
 * dictated message is still on its way beside the slot, as no Dictate starts for it then.
 */
internal fun ConversationDictationController.canQueueDictation(
    accountRef: String,
    groupIdHex: String,
): Boolean =
    followUp.queue.size < MAX_QUEUED &&
        !sendBesideSlotFor(accountRef, groupIdHex) &&
        followUp.queue.all { it.phase == Phase.Sealed } &&
        !followUp.discardClosing &&
        !foregroundMicrophoneRequired &&
        !microphone.held &&
        inActiveRecognitionState &&
        finishRequested &&
        !recoveryHandedToComposer &&
        retainedAudioFailure == null &&
        state.target?.mode == ConversationDictationMode.InApp &&
        supportsFollowUpCapture &&
        runCatching { targetAvailable(accountRef, groupIdHex) }.getOrDefault(false)

/** Accepts the Continue gesture for the active dictation's conversation. */
internal fun ConversationDictationController.continueDictation(): Boolean {
    val target = continueTarget ?: return rejectFollowUp()
    val key = ConversationDictationKey.from(target.accountRef, target.groupIdHex)
    val replyOwner = followUp.queue.lastOrNull { it.key == key }?.target ?: target
    val queued =
        queueDictation(
            target.accountRef,
            target.groupIdHex,
            replyOwner.replyToMessageIdHex,
            replyOwner.outgoingTranslation?.let { choice ->
                followUp.captureTranslationProvider()?.let { choice.copy(provider = it) } ?: choice
            },
            replyOwner.editingMessageId,
        )
    if (queued && replyOwner.translationEditedSince) keepQueuedWordsInDraft(target.accountRef, target.groupIdHex)
    return queued
}

/**
 * Accepts a recording for any conversation while earlier dictations are still being transcribed.
 *
 * A composer supplies its current reply. Continue supplies the reply from its conversation's dictation.
 */
internal fun ConversationDictationController.queueDictation(
    accountRef: String,
    groupIdHex: String,
    replyToMessageIdHex: String?,
    outgoingTranslation: ConversationDictationTranslationChoice? = null,
    editingMessageId: String? = null,
): Boolean {
    val previous = followUp.pending?.target ?: state.target
    if (previous == null || !canQueueDictation(accountRef, groupIdHex)) return rejectFollowUp()
    val target =
        previous.copy(
            accountRef = accountRef,
            groupIdHex = groupIdHex,
            replyToMessageIdHex = replyToMessageIdHex,
            outgoingTranslation = outgoingTranslation,
            editingMessageId = editingMessageId,
            translationEditedSince = false,
            replyChangedSince = false,
        )
    if (followUp.queue.isEmpty()) {
        followUp.resetChain()
        followUp.drainingKey = state.target?.let { ConversationDictationKey.from(it.accountRef, it.groupIdHex) }
    }
    val sessionId = ++nextSessionId
    followUp.queue = followUp.queue + ConversationDictationFollowUpOwner.Pending(sessionId, target, Phase.Arming)
    notificationActionGeneration += 1L
    val sameConversation = previous.matchesConversation(accountRef, groupIdHex)
    conversationDictationDiagnostic(
        "event=follow_up action=requested accepted=true follow_up_session=$sessionId " +
            "queued=${followUp.queue.size} same_conversation=$sameConversation",
    )
    armFollowUpCapture()
    return true
}

private fun rejectFollowUp(): Boolean {
    conversationDictationDiagnostic("event=follow_up action=requested accepted=false")
    return false
}

/**
 * Opens the follow-up recorder only after the previous one released the microphone.
 *
 * Android can block the microphone while the earlier dictation is still being transcribed. A recorder opened then
 * would record silence, so access is read first and a blocked recording is dropped like any other that fails to
 * start: nothing listens, and nothing is heard or felt.
 */
internal fun ConversationDictationController.armFollowUpCapture() {
    val pending = followUp.pending?.takeIf { it.phase == Phase.Arming } ?: return
    if (!inActiveRecognitionState || foregroundMicrophoneRequired || microphone.held) return
    val access = runCatching { platform.microphoneAccess() }.getOrNull()
    val started =
        access == ConversationDictationMicrophoneAccess.Granted &&
            microphone.acquire(pending.sessionId) &&
            runCatching { onBeforeRecognition(pending.target) }.isSuccess &&
            runCatching { platform.followUpCaptures()?.beginFollowUp(pending.sessionId) }.getOrNull() == true
    conversationDictationDiagnostic("event=follow_up action=capture started=$started")
    if (started) {
        playListeningCue(pending.sessionId)
        followUp.replaceNewest(pending.copy(phase = Phase.Capturing))
        runCatching {
            platform.followUpCaptures()?.onFollowUpClosed(pending.sessionId) { sealEndedFollowUp(pending.sessionId) }
        }
        // A dictation that only has its Send left does not make this recording wait for it.
        stepAsideForWaitingRecording()
    } else {
        followUp.removeNewest()
        finishPlaybackInterruption(pending.sessionId)
    }
}

/**
 * A recorder that stopped by itself hears nothing more, so its recording must not look open until it is promoted.
 * Promotion can also come first. A recording that is live by then finishes as one that was cut short.
 */
private fun ConversationDictationController.sealEndedFollowUp(sessionId: Long) {
    val pending = followUp.pending
    if (pending?.sessionId == sessionId && pending.phase == Phase.Capturing) {
        sealFollowUp()
    } else if (finishRequested || state.sessionId != sessionId) {
        finishPlaybackInterruption(sessionId)
    } else {
        finishRetainedCutShort(sessionId)
    }
}

/** Ends follow-up recording and keeps what was said; a recording that never opened is dropped. */
internal fun ConversationDictationController.sealFollowUp(requested: ConversationDictationDeliveryMode? = null) {
    val pending = followUp.pending ?: return
    val mode = pending.target.deliveryMode(requested)
    when (pending.phase) {
        Phase.Sealed -> Unit
        Phase.Arming -> followUp.removeNewest()
        Phase.Capturing -> {
            followUp.replaceNewest(
                pending.copy(
                    phase = Phase.Sealed,
                    mode = mode,
                    translationLockGeneration = translationAppLock.captureGeneration(),
                    sendNeedsDraftReview = pending.sendNeedsDraftReview && requested == null,
                ),
            )
            conversationDictationDiagnostic("event=follow_up action=sealed chosen=${mode?.name ?: "none"}")
            val closed: () -> Unit = { finishPlaybackInterruption(pending.sessionId) }
            val finished = runCatching { platform.followUpCaptures()?.finishFollowUp(pending.sessionId, closed) }
            if (finished.getOrNull() != true) {
                closed()
            }
        }
    }
}

/** An explicit Paste or Send during the overlap belongs to the follow-up, never to the previous session. */
internal fun ConversationDictationController.followUpTakesCompletion(
    mode: ConversationDictationDeliveryMode?,
    automatic: Boolean,
): Boolean {
    if (mode == null || automatic || !followUpAwaitingPrevious) return false
    if (followUpAcceptsCompletion == true) sealFollowUp(mode)
    return true
}

/**
 * Applies how the dictation that just left the slot ended to the recordings that wait behind it: those for a chat
 * that was removed are discarded, and after a Send that did not arrive a later Send for that chat keeps its words.
 */
internal fun ConversationDictationController.settleFinishedForFollowUps(previousDelivered: Boolean) {
    val finished = followUp.drainingKey
    if (draftTargetRemoved) {
        draftTargetRemoved = false
        discardFollowUps("target_removed") { it.key == finished }
    }
    if (finished != null && !previousDelivered) followUp.undelivered += finished
}
