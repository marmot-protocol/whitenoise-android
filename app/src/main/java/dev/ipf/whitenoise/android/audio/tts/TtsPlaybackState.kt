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
