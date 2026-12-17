package dev.ipf.whitenoise.android.audio.tts

/** Latest safe navigation target for one active conversation-backed TTS session. */
internal data class TtsConversationDestination(
    override val accountRef: String,
    override val groupIdHex: String,
    override val sessionId: Long,
    val passage: TtsPassage,
) : dev.ipf.whitenoise.android.audio.PlaybackConversationDestination {
    override val messageIdHex: String get() = passage.messageIdHex
    override val ttsFocusSessionId: Long get() = sessionId
}

/**
 * Joins independently updated owner and playback state only when they still
 * describe the same active session. A stale owner must never route a newer
 * queue into its account or conversation.
 */
internal fun ttsConversationDestination(
    source: TtsConversationSource?,
    state: TtsState,
): TtsConversationDestination? {
    val passage = state.passage?.takeIf { it.messageIdHex.isNotBlank() } ?: return null
    val active = state is TtsState.Speaking || state is TtsState.Paused
    return source
        ?.takeIf { active && it.sessionId == state.sessionId }
        ?.let { TtsConversationDestination(it.accountRef, it.groupIdHex, it.sessionId, passage) }
}
