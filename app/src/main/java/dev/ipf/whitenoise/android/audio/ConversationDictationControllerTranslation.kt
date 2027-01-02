package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.translation.translateWhileDictationOriginCurrent

/**
 * Translate the complete source under the translator's own deadline, then admit the existing
 * origin-fenced dispatch. The handoff deadline starts with that dispatch, which rechecks the choice.
 * If the user leaves the conversation or the app before or during translation, falls back to [detachedTranslation]
 * while failing closed on any explicit choice invalidation or mounted composer mismatch. Behind another app the
 * composer stays mounted with its choice but may not translate, so only its choice counts there.
 */
@Suppress("ReturnCount", "CyclomaticComplexMethod")
internal suspend fun ConversationDictationController.prepareOutgoingTranslation(
    sessionId: Long,
    request: ConversationDictationSendRequest,
    target: ConversationDictationTarget,
): ConversationDictationSend? {
    if (replyInvalidatedFor(sessionId)) return null
    val choice = target.outgoingTranslation ?: return sendTranscriptIfOriginUnchanged
    val intent = completionOf(sessionId).intent

    /** Checks whether the original Send still has lock admission and the same reply and translation choice. */
    fun keepsOrigin() = intent.translationAllowed() && keepsTranslationChoice(sessionId, target, choice)

    if (!intent.awaitTranslationAdmission() || !keepsOrigin()) return null
    val mountedBinding = composerTranslationBinding?.takeIf { it.matches(target) }
    if (mountedBinding != null) {
        if (mountedBinding.resolve()?.currentEpoch() != null) {
            return prepareMountedOutgoingTranslation(
                mountedBinding,
                request,
                target,
                ::keepsOrigin,
                intent,
            )
        }
    }
    val detached = detachedTranslation(target, choice)?.takeIf { it.choice == choice }
    val epoch = detached?.currentEpoch() ?: return null

    /** Checks whether the originating translation choice and detached runtime still match. */
    fun originCurrent() = keepsOrigin() && detached.currentEpoch() == epoch
    val outgoing =
        translateWhileDictationOriginCurrent(
            ::originCurrent,
            intent::translationAllowed,
            intent::awaitTranslationAdmission,
        ) {
            detached.translate(request.payload)
        }
    return if (outgoing.isNullOrBlank()) {
        null
    } else {
        sendTranscriptIfOriginUnchanged.withTranslatedPayload(
            outgoing,
            ::originCurrent,
            intent::awaitTranslationAdmission,
        )
    }
}

/**
 * Translates an outgoing transcript through the mounted composer binding while capturing a runtime-generation fence so
 * a mounted-to-detached transition still fails closed on runtime reset, lock, account switch, or remounted change.
 * Leaving the app ends the composer's own permission to translate, which that same fence then stands in for.
 */
private suspend fun ConversationDictationController.prepareMountedOutgoingTranslation(
    mountedBinding: ConversationDictationTranslationBinding,
    request: ConversationDictationSendRequest,
    target: ConversationDictationTarget,
    keepsOrigin: () -> Boolean,
    intent: ConversationDictationCompletionIntent,
): ConversationDictationSend? {
    val translation = mountedBinding.resolve()?.takeIf { it.choice == target.outgoingTranslation } ?: return null
    val epoch = translation.currentEpoch() ?: return null
    val detachedFence = detachedTranslation(target, translation.choice)
    val detachedEpoch = detachedFence?.currentEpoch()

    /** Checks the mounted translation origin, or its runtime fence when the composer disappears. */
    fun originCurrent(): Boolean {
        if (!keepsOrigin()) return false
        if (detachedFence != null) return detachedEpoch != null && detachedFence.currentEpoch() == detachedEpoch
        val currentBinding = composerTranslationBinding
        return when {
            currentBinding === mountedBinding -> translation.currentEpoch() == epoch
            currentBinding?.matches(target) == true -> currentBinding.resolve()?.currentEpoch() != null
            else -> false
        }
    }
    val outgoing =
        translateWhileDictationOriginCurrent(
            ::originCurrent,
            intent::translationAllowed,
            intent::awaitTranslationAdmission,
        ) {
            translation.translate(request.payload)
        }
    return outgoing
        ?.takeIf { it.isNotBlank() }
        ?.let {
            sendTranscriptIfOriginUnchanged.withTranslatedPayload(
                it,
                ::originCurrent,
                intent::awaitTranslationAdmission,
            )
        }
}

/** A departed composer may leave its original Send running. A changed reply or language stops it. */
private fun ConversationDictationController.keepsTranslationChoice(
    sessionId: Long,
    target: ConversationDictationTarget,
    choice: ConversationDictationTranslationChoice,
): Boolean =
    !translationInvalidatedFor(sessionId) &&
        !replyInvalidatedFor(sessionId) &&
        targetReplyAvailable(target.accountRef, target.groupIdHex, target.replyToMessageIdHex) != false &&
        composerTranslationBinding?.takeIf { it.matches(target) }?.keeps(choice) != false
