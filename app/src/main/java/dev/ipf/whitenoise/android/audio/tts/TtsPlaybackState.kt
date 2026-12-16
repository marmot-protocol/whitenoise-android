package dev.ipf.whitenoise.android.audio.tts

sealed interface TtsState {
    /** Changes only when a new playback queue is started, not on pause or requeue. */
    val sessionId: Long
    val chunkIndex: Int
    val chunkCount: Int
    val messageIndex: Int
    val messageCount: Int
    val sentenceIndexWithinMessage: Int
    val sentenceCountWithinMessage: Int
    val messagePreview: String
    val messageProgressFraction: Float
    val messageProgressGeneration: Long
    val passage: TtsPassage?

    data class Idle(
        override val sessionId: Long = 0L,
        override val chunkIndex: Int = 0,
        override val chunkCount: Int = 0,
        override val messageIndex: Int = 0,
        override val messageCount: Int = 0,
        override val sentenceIndexWithinMessage: Int = 0,
        override val sentenceCountWithinMessage: Int = 0,
        override val messagePreview: String = "",
        override val messageProgressFraction: Float = 0f,
        override val messageProgressGeneration: Long = 0L,
        override val passage: TtsPassage? = null,
    ) : TtsState

    data class Preparing(
        val retained: TtsState,
    ) : TtsState by retained {
        override val passage: TtsPassage? = null
    }

    data class Speaking(
        override val sessionId: Long = 0L,
        override val chunkIndex: Int,
        override val chunkCount: Int,
        override val messageIndex: Int,
        override val messageCount: Int,
        override val sentenceIndexWithinMessage: Int,
        override val sentenceCountWithinMessage: Int,
        override val messagePreview: String,
        override val messageProgressFraction: Float = 0f,
        override val messageProgressGeneration: Long = 0L,
        override val passage: TtsPassage? = null,
    ) : TtsState

    data class Paused(
        val error: TtsError? = null,
        override val sessionId: Long = 0L,
        override val chunkIndex: Int,
        override val chunkCount: Int,
        override val messageIndex: Int,
        override val messageCount: Int,
        override val sentenceIndexWithinMessage: Int,
        override val sentenceCountWithinMessage: Int,
        override val messagePreview: String,
        override val messageProgressFraction: Float = 0f,
        override val messageProgressGeneration: Long = 0L,
        override val passage: TtsPassage? = null,
    ) : TtsState

    data class Error(
        val error: TtsError,
        override val sessionId: Long = 0L,
        override val chunkIndex: Int,
        override val chunkCount: Int,
        override val messageIndex: Int,
        override val messageCount: Int,
        override val sentenceIndexWithinMessage: Int,
        override val sentenceCountWithinMessage: Int,
        override val messagePreview: String,
        override val messageProgressFraction: Float = 0f,
        override val messageProgressGeneration: Long = 0L,
        override val passage: TtsPassage? = null,
    ) : TtsState
}

enum class TtsError {
    Network,
    Synthesis,
    AudioFocusDenied,
}

/**
 * What a navigation request did. Edge outcomes are only reported when the
 * caller asked for edge deferral — they mean the queue deliberately did NOT
 * complete or clamp, leaving the cursor for a history load to resolve.
 */
enum class TtsNavigationOutcome {
    Moved,
    Completed,
    AtOlderEdge,
    AtNewerEdge,
    Inactive,
}

/** Exact result of an explicit sentence seek within the active queue window. */
enum class TtsSeekResult {
    Repositioned,
    RepositionedAcrossMessages,
    MessageNotInWindow,
    SentenceOutOfRange,
    SessionInactive,
}

/**
 * How the outcome of a deferred edge request resolves the cursor it left
 * behind. The tap's meaning was fixed when it armed the deferral, so the
 * outcome only names the verdict — the queue applies it under its own lock,
 * where the cursor it has to reason about cannot drift underneath it.
 */
internal enum class TtsEdgeSettlement {
    /** The request repositioned playback itself, or had nothing to add. */
    Resolved,

    /** Retryable failure: the window and cursor stay put for a re-tap. */
    Retained,

    /** Older history really ended: the window replays from its first sentence. */
    RestartedWindow,

    /** Newer history really ended: the session ends, like an undeferred tail tap. */
    CompletedSession,
}

/** Which sentence of the target message a window replacement lands on. */
internal enum class TtsWindowSentenceTarget {
    First,
    Last,
}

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

/** Joins owner and playback state only when both still describe the same active session. */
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

/** Resolved display context belonging to one speech projection, not a profile cache. */
data class TtsMentionPresentation(
    val names: Map<String, String?>,
) {
    /** Resolves only the names frozen for this speech projection. */
    fun displayName(key: String): String? = names[key]
}
