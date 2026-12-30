package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.MAX_PARKED_RECOVERIES

/** Whether this chat has a recording set aside that was never transcribed. */
internal fun ConversationDictationController.hasParkedComposerAudio(
    accountRef: String,
    groupIdHex: String,
): Boolean = parkedRecoveries.any { it.belongsTo(accountRef, groupIdHex) }

/** Whether a dictation for this chat is running, queued or still sending, or left a recording that waits. */
internal fun ConversationDictationController.holdsDictationFor(
    accountRef: String,
    groupIdHex: String,
): Boolean =
    isOwnedBy(accountRef, groupIdHex) ||
        hasParkedComposerAudio(accountRef, groupIdHex) ||
        followUp.queue.any { it.target.matchesConversation(accountRef, groupIdHex) } ||
        asideDeliveries.all.any { it.target.matchesConversation(accountRef, groupIdHex) }

/** The receipt of this chat's newest set-aside recording, the ones before it follow once that one is settled. */
internal fun ConversationDictationController.parkedComposerAccess(
    accountRef: String,
    groupIdHex: String,
): ConversationDictationComposerAccess? =
    parkedRecoveries.lastOrNull { it.belongsTo(accountRef, groupIdHex) }?.let { parked ->
        ConversationDictationComposerAccess(
            parked.failure.sessionId,
            parked.actionGeneration,
            ConversationDictationComposerPhase.RemainingAudio,
            parked.failure.cause ?: parked.failure.reason,
        )
    }

/** Destroys the matching recordings: their chat, account or message edit is gone. */
internal fun ConversationDictationController.discardParkedRecordings(matches: (ParkedRecovery) -> Boolean) {
    parkedRecoveries.filter(matches).forEach { parked ->
        parkedRecoveries.remove(parked)
        parked.audio.discard()
    }
}

/** Keeps closed audio under its origin while releasing the active session for another recording. */
@Suppress("ReturnCount") // Refuse each unsafe transfer before changing either owner.
internal fun ConversationDictationController.keepComposerAudioForLater(
    access: ConversationDictationComposerAccess,
): Boolean {
    val failed = state as? ConversationDictationState.Failed ?: return false
    val ownsFailure =
        access.sessionId == failed.sessionId && access.actionGeneration == notificationActionGeneration
    val safeToKeep =
        !foregroundMicrophoneRequired &&
            failed.reason != ConversationDictationFailure.DeliveryUnknown &&
            !hasUnrecoveredTranscript
    if (!ownsFailure || !safeToKeep) return false
    val pendingAudio = runCatching(platform::callerAudioHasPending).getOrNull() ?: return false
    if (!pendingAudio) {
        cancelSession()
        return true
    }
    if (parkedRecoveries.size >= MAX_PARKED_RECOVERIES) return false
    val audio = runCatching(platform::parkCallerAudio).getOrNull() ?: return false
    parkedRecoveries +=
        ParkedRecovery(
            failed,
            audio,
            completion.parkDraftRecovery(),
            notificationActionGeneration,
            recognition.snapshot(),
        )
    conversationDictationDiagnostic("event=recovery_owner_release session=${failed.sessionId} outcome=parked")
    retainedAudioFailure = null
    clearRecognitionSession(cancel = false)
    resetTranscriptSession()
    recoveryHandedToComposer = false
    state = ConversationDictationState.Idle
    promoteFollowUp(previousDelivered = false)
    return true
}

/** Whether the current failure can trade places with a parked recording, which frees the one place it may need. */
internal fun ConversationDictationController.canTradePlaces(failed: ConversationDictationState.Failed): Boolean =
    failedComposerPhase(failed) in
        setOf(ConversationDictationComposerPhase.RemainingAudio, ConversationDictationComposerPhase.Ready)

/** Puts a set-aside recording back in charge of the controller. A refusal leaves it where it was. */
@Suppress("ReturnCount", "ktlint:standard:function-signature") // One line would pass 120 columns.
internal fun ConversationDictationController.restoreParkedRecovery(
    access: ConversationDictationComposerAccess,
): Boolean {
    val slot = parkedRecoveries.indexOfFirst { it.isShownBy(access) }
    val parked = parkedRecoveries.getOrNull(slot)
    if (parked == null || foregroundMicrophoneRequired) return false
    if (!runCatching { targetAvailable(parked.failure.target) }.getOrDefault(false)) return false
    // The recording being retried frees one place, which a later failure still on screen can take. A dictation that
    // already waits its turn goes on after the retry, because either of them needs the controller.
    parkedRecoveries.removeAt(slot)
    val restored =
        followUp.whileHeld { settleCurrentFailure() && runCatching(parked.audio::restore).getOrDefault(false) }
    if (!restored) {
        parkedRecoveries.add(slot.coerceAtMost(parkedRecoveries.size), parked)
        promoteFollowUp(previousDelivered = false)
        return false
    }
    val retried = parked.failure.target
    followUp.waitBehind(ConversationDictationKey.from(retried.accountRef, retried.groupIdHex))
    draftTargetRemoved = false
    captureClosureGeneration += 1L
    notificationActionGeneration += 1L
    completion.restoreDraftRecovery(parked.draft)
    recognition.restore(parked.recognition)
    retainedAudioFailure = parked.failure.cause ?: parked.failure.reason
    finishRequested = true
    // Keep for later is explicit local retention; resuming it never sends an old message automatically.
    completion.intent.reset()
    completion.intent.choose(ConversationDictationDeliveryMode.PasteIntoDraft)
    recoveryHandedToComposer = true
    state = parked.failure
    return true
}

/** One recording set aside in memory with everything a later Retry needs. */
internal data class ParkedRecovery(
    val failure: ConversationDictationState.Failed,
    val audio: ConversationDictationParkedAudio,
    val draft: ConversationDictationDraftRecovery,
    val actionGeneration: Long,
    val recognition: ConversationDictationRecognitionCoordinator.Snapshot,
) {
    /** Whether this recording was made for the supplied chat. */
    fun belongsTo(
        accountRef: String,
        groupIdHex: String,
    ): Boolean = failure.target.matchesConversation(accountRef, groupIdHex)

    /** Whether [access] displays exactly this recording, not an earlier or later one of the same chat. */
    fun isShownBy(access: ConversationDictationComposerAccess): Boolean {
        val sameFailure = failure.sessionId == access.sessionId
        return sameFailure && actionGeneration == access.actionGeneration
    }
}
