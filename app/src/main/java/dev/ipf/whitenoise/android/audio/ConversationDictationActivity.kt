package dev.ipf.whitenoise.android.audio

/** What a conversation's dictation is doing, as shown outside the conversation. */
internal enum class ConversationDictationActivity {
    Listening,
    Transcribing,
}

/**
 * Passive chat-list status: whether this conversation is capturing speech or turning it into text.
 * Once the finished transcript is being sent, the row's pending message speaks for it instead,
 * unless a follow-up recording is still capturing.
 */
internal fun ConversationDictationController.chatListActivity(
    accountRef: String,
    groupIdHex: String,
): ConversationDictationActivity? =
    if (!isOwnedBy(accountRef, groupIdHex)) {
        null
    } else {
        when (state) {
            is ConversationDictationState.Starting,
            is ConversationDictationState.Listening,
            is ConversationDictationState.Processing,
            ->
                when {
                    captureInProgress -> ConversationDictationActivity.Listening
                    deliveryInProgress -> null
                    else -> ConversationDictationActivity.Transcribing
                }
            is ConversationDictationState.ProviderActivityActive -> ConversationDictationActivity.Listening
            // Provider checks and pending launches have not opened capture yet.
            else -> null
        }
    }
