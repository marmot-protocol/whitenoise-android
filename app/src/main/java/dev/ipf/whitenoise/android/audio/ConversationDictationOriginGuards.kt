package dev.ipf.whitenoise.android.audio

/** Publish the composer choice for the Binder worker and latch a change for any in-progress Send. */
internal var ConversationDictationController.composerTranslationBinding: ConversationDictationTranslationBinding?
    get() = translationBinding
    set(value) {
        translationBinding = value
        syncTranslationBinding(value)
    }

/** Records translation invalidation when a remounted composer's choice no longer matches the captured origin. */
internal fun ConversationDictationController.syncTranslationBinding(binding: ConversationDictationTranslationBinding?) {
    syncAsideTranslationBinding(binding)
    val target = state.target ?: return
    val activeTranslation = inActiveRecognitionState && target.outgoingTranslation != null
    val mismatched =
        binding != null &&
            binding.matches(target) &&
            binding.resolve()?.choice != target.outgoingTranslation
    if (activeTranslation && mismatched) originTranslationInvalidatedSessionId = state.sessionId
}

/** Latches a mounted reply/edit mismatch before the composer unmounts so detached Send still fails closed. */
internal fun ConversationDictationController.noteMountedOriginDetaching(
    accountRef: String?,
    groupIdHex: String,
    replyToMessageIdHex: String?,
    editingMessageId: String?,
) {
    val target = state.target
    val sessionId = state.sessionId
    if (accountRef != null) {
        noteAsideReplyShown(accountRef, groupIdHex, replyToMessageIdHex, editingMessageId)
        noteQueuedReplyShown(accountRef, groupIdHex, replyToMessageIdHex, editingMessageId)
    }
    if (target == null || sessionId == null || accountRef == null) return
    val activeOrigin =
        inActiveRecognitionState &&
            !sendHoldsDraft &&
            target.matchesConversation(accountRef, groupIdHex)
    val mismatched = !target.isShownBy(replyToMessageIdHex, editingMessageId)
    if (activeOrigin && mismatched) originReplyInvalidatedSessionId = sessionId
}

/**
 * Takes the reply from the recordings that wait for this chat if its composer shows something else as it closes. By the
 * time of their turn nobody could tell any more, and Send would publish them with the reply that the person left.
 */
private fun ConversationDictationController.noteQueuedReplyShown(
    accountRef: String,
    groupIdHex: String,
    shownReplyId: String?,
    shownEditId: String?,
) {
    followUp.queue =
        followUp.queue.map { pending ->
            val target = pending.target
            val recorded = pending.phase != ConversationDictationFollowUpOwner.Phase.Arming
            val ownsReply = recorded && target.editingMessageId == null
            if (
                ownsReply &&
                target.matchesConversation(accountRef, groupIdHex) &&
                !target.isShownBy(shownReplyId, shownEditId)
            ) {
                pending.copy(target = target.withoutReply())
            } else {
                pending
            }
        }
}

/** The target of words whose reply was left, which only the draft can still take. */
private fun ConversationDictationTarget.withoutReply() = copy(replyToMessageIdHex = null, replyChangedSince = true)

/** Latches an explicit user translation toggle-off or target switch so a later detach cannot send stale output. */
internal fun ConversationDictationController.noteOriginTranslationChoiceInvalidated(
    accountRef: String,
    groupIdHex: String,
) {
    keepQueuedWordsInDraft(accountRef, groupIdHex, onlyTranslated = true)
    noteAsideTranslationChanged(accountRef, groupIdHex)
    val target = state.target ?: return
    val sessionId = state.sessionId ?: return
    if (
        inActiveRecognitionState &&
        target.outgoingTranslation != null &&
        target.matchesConversation(accountRef, groupIdHex)
    ) {
        originTranslationInvalidatedSessionId = sessionId
    }
}

/**
 * Makes the recordings that wait for this chat join its draft instead of being sent. The person changed the translation
 * since they were queued, which stays editable while another chat's dictation is transcribed. This also holds for a
 * recording queued with Translate off, because sending would leave the edit out. A changed choice alone concerns
 * [onlyTranslated] recordings.
 */
internal fun ConversationDictationController.keepQueuedWordsInDraft(
    accountRef: String,
    groupIdHex: String,
    onlyTranslated: Boolean = false,
) {
    followUp.queue =
        followUp.queue.map { pending ->
            val target = pending.target
            val concerned = !onlyTranslated || target.outgoingTranslation != null
            if (concerned && target.matchesConversation(accountRef, groupIdHex)) {
                pending.copy(target = target.copy(translationEditedSince = true))
            } else {
                pending
            }
        }
}

/**
 * Reply identity is part of the immutable origin, not mutable composer decoration. A mounted controller must
 * still match both null and non-null reply origins. With no mounted controller, capture/drain and direct
 * detached Send keep the immutable reply origin when [allowDetachedReply] is true, while composer-bound
 * operations require a mounted reply context.
 */
internal fun ConversationDictationController.targetAvailable(
    target: ConversationDictationTarget,
    allowDetachedReply: Boolean = false,
): Boolean {
    val replyInvalidated =
        state.target == target && state.sessionId != null && originReplyInvalidatedSessionId == state.sessionId
    return when {
        replyInvalidated || !targetAvailable(target.accountRef, target.groupIdHex) -> false
        target.editingMessageId != null -> messageEditOpen(target) ?: allowDetachedReply
        else ->
            when (targetReplyAvailable(target.accountRef, target.groupIdHex, target.replyToMessageIdHex)) {
                true -> true
                false -> false
                null -> allowDetachedReply || target.replyToMessageIdHex == null
            }
    }
}

/**
 * Whether recognition may go on for [target], also while its reply is not on screen. A recording that already gave up
 * its reply only needs its chat, whatever reply is open there now.
 */
internal fun ConversationDictationController.recognitionTargetAvailable(target: ConversationDictationTarget): Boolean =
    if (target.replyChangedSince) {
        targetAvailable(target.accountRef, target.groupIdHex)
    } else {
        targetAvailable(target, allowDetachedReply = true)
    }

/** Safe drain-time availability check that allows an unmounted reply target to finish streaming/sending. */
internal fun ConversationDictationController.targetAvailableForDrain(target: ConversationDictationTarget): Boolean =
    runCatching { recognitionTargetAvailable(target) }.getOrDefault(false)

/**
 * Whether kept speech can still join its chat. Recovery only pastes, so a lost reply rules out Send and nothing else,
 * while an edit must be open to receive text.
 */
internal fun ConversationDictationController.recoveryTargetAvailable(target: ConversationDictationTarget): Boolean =
    runCatching {
        if (target.editingMessageId == null) {
            targetAvailable(target.accountRef, target.groupIdHex)
        } else {
            targetAvailable(target)
        }
    }.getOrDefault(false)

/** The queued target with the draft as it is now. Speech whose reply is gone can still join that draft. */
internal fun ConversationDictationController.promotedTarget(
    queued: ConversationDictationTarget,
    draft: ConversationDictationDraftSnapshot,
): ConversationDictationTarget? {
    val target =
        queued.copy(
            capturedDraft = draft.value.copy(composition = null),
            capturedDraftRevision = draft.revision,
            finishAfterSilenceMillis = finishAfterSilenceMillis()?.takeIf { millis -> millis > 0L },
            silenceDeliveryMode = silenceDeliveryMode(),
        )
    return when {
        targetAvailableForDrain(target) -> target
        recoveryTargetAvailable(target) -> target.withoutReply()
        else -> null
    }
}
