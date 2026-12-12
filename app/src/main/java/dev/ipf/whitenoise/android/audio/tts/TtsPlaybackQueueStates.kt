package dev.ipf.whitenoise.android.audio.tts

internal data class TtsQueueSessionMeta(
    val sessionId: Long,
    val messageProgressGeneration: Long,
)

internal data class TtsQueuePositionState(
    val sessionId: Long,
    val chunkIndex: Int,
    val chunkCount: Int,
    val messageIndex: Int,
    val messageCount: Int,
    val sentenceIndex: Int,
    val sentenceCount: Int,
    val messagePreview: String,
    val messageProgressFraction: Float,
    val messageProgressGeneration: Long,
)

internal fun buildBeforePlaybackErrorState(
    error: TtsError,
    meta: TtsQueueSessionMeta,
    chunkCount: Int,
    messageCount: Int,
    messagePreview: String,
): TtsState.Error =
    TtsState.Error(
        error = error,
        sessionId = meta.sessionId,
        chunkIndex = 0,
        chunkCount = chunkCount,
        messageIndex = 0,
        messageCount = messageCount,
        sentenceIndexWithinMessage = 0,
        sentenceCountWithinMessage = 0,
        messagePreview = messagePreview,
        messageProgressFraction = 0f,
        messageProgressGeneration = meta.messageProgressGeneration,
    )

internal fun buildCompletedIdleState(
    meta: TtsQueueSessionMeta,
    chunkCount: Int,
    messageCount: Int,
    lastSentenceCount: Int,
    lastPreview: String,
): TtsState.Idle =
    TtsState.Idle(
        sessionId = meta.sessionId,
        chunkIndex = chunkCount,
        chunkCount = chunkCount,
        messageIndex = messageCount,
        messageCount = messageCount,
        sentenceIndexWithinMessage = lastSentenceCount,
        sentenceCountWithinMessage = lastSentenceCount,
        messagePreview = lastPreview,
        messageProgressFraction = 1f,
        messageProgressGeneration = meta.messageProgressGeneration,
    )

internal fun buildSpeakingTtsState(
    position: TtsQueuePositionState,
    passage: TtsPassage?,
): TtsState.Speaking =
    TtsState.Speaking(
        sessionId = position.sessionId,
        chunkIndex = position.chunkIndex,
        chunkCount = position.chunkCount,
        messageIndex = position.messageIndex,
        messageCount = position.messageCount,
        sentenceIndexWithinMessage = position.sentenceIndex,
        sentenceCountWithinMessage = position.sentenceCount,
        messagePreview = position.messagePreview,
        messageProgressFraction = position.messageProgressFraction,
        messageProgressGeneration = position.messageProgressGeneration,
        passage = passage,
    )

internal fun buildPausedTtsState(
    error: TtsError?,
    position: TtsQueuePositionState,
    passage: TtsPassage?,
): TtsState.Paused =
    TtsState.Paused(
        error = error,
        sessionId = position.sessionId,
        chunkIndex = position.chunkIndex,
        chunkCount = position.chunkCount,
        messageIndex = position.messageIndex,
        messageCount = position.messageCount,
        sentenceIndexWithinMessage = position.sentenceIndex,
        sentenceCountWithinMessage = position.sentenceCount,
        messagePreview = position.messagePreview,
        messageProgressFraction = position.messageProgressFraction,
        messageProgressGeneration = position.messageProgressGeneration,
        passage = passage,
    )
