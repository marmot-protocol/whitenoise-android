package dev.ipf.whitenoise.android.audio.tts

/**
 * The read-aloud message a message jump was chosen on: its session, its place in the queue and its progress
 * generation. A jump that carries one moves only while that message is still the one playing.
 */
data class TtsMessageCursor(
    val sessionId: Long,
    val messageIndex: Int,
    val messageProgressGeneration: Long,
) {
    fun matches(state: TtsState): Boolean = this == of(state)

    companion object {
        fun of(state: TtsState) = TtsMessageCursor(state.sessionId, state.messageIndex, state.messageProgressGeneration)
    }
}

/**
 * Moves to the next message from [expected], or from wherever playback is when it is null. The cursor is checked
 * under the controller lock that commits the move, which speech completion also holds, so a message that finished
 * after the jump was chosen cannot turn it into a skip past the following one. Null when the cursor no longer
 * matches; playback and history then stay as they are.
 */
internal fun TtsController.skipNextMessageFrom(
    expected: TtsMessageCursor?,
    deferAtEdge: Boolean,
): TtsNavigationOutcome? =
    synchronized(this) {
        if (expected?.matches(state.value) == false) null else skipNextMessage(deferAtEdge)
    }

/** The previous-message counterpart of [skipNextMessageFrom], under the same lock and with the same cursor rule. */
internal fun TtsController.skipPreviousMessageFrom(
    expected: TtsMessageCursor?,
    deferAtEdge: Boolean,
): TtsNavigationOutcome? =
    synchronized(this) {
        if (expected?.matches(state.value) == false) null else skipPreviousMessage(deferAtEdge)
    }
