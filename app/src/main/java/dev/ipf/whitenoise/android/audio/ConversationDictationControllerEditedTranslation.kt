package dev.ipf.whitenoise.android.audio

/**
 * Turns Send into Paste while a hand-edited translation is waiting, whether [target] captured it or it returned to the
 * draft since. The dictated text belongs to the original, which the edit then no longer matches, so sending either of
 * them has to be the person's next choice.
 */
internal fun ConversationDictationController.keepForEditedTranslation(target: ConversationDictationTarget) {
    if (requestedDeliveryMode != ConversationDictationDeliveryMode.SendOnFinish) return
    if (!editedTranslationHoldsSend(target)) return
    conversationDictationDiagnostic("event=send_outcome outcome=retained reason=edited_translation")
    completion.intent.choose(ConversationDictationDeliveryMode.PasteIntoDraft)
}

/** Whether a Send for [target] has to become a Paste, because a hand-edited translation is waiting. */
internal fun ConversationDictationController.editedTranslationHoldsSend(target: ConversationDictationTarget): Boolean =
    target.waitsForTranslationChoice || editedTranslationWaits(target)

/** Whether the draft of [target] holds an edited translation now. A draft that cannot be read stops Send by itself. */
private fun ConversationDictationController.editedTranslationWaits(target: ConversationDictationTarget): Boolean =
    runCatching { readDraft(target.accountRef, target.groupIdHex) }.getOrNull()?.editedTranslationWaits == true
