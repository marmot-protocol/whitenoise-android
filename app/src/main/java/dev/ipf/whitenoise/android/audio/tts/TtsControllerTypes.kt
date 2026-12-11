package dev.ipf.whitenoise.android.audio.tts

import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSpeechMessage

internal interface TtsAudioFocus {
    fun acquire(
        onFocusLoss: () -> Unit,
        onOwnerSurrender: () -> Unit,
    ): Boolean

    /** Requests focus appropriate for ordinary playback or explicit media mixing. */
    fun acquire(
        mode: TtsAudioFocusMode,
        onFocusLoss: () -> Unit,
        onOwnerSurrender: () -> Unit,
    ): Boolean = acquire(onFocusLoss, onOwnerSurrender)

    fun release()
}

/** Audio-focus policy for the current read-aloud session. */
internal enum class TtsAudioFocusMode {
    Full,
    MediaMix,
}

/** User-relevant reason the most recent start request did not begin. */
internal enum class TtsStartFailure {
    None,
    AudioFocusDenied,
    EngineUnavailable,
    UnsupportedLanguage,
    EmptyContent,
}

internal const val TTS_PREVIEW_MAX_LENGTH = 120

/** The exact session-owned table used by the engine, shared with visible hit testing. */
internal fun resolvePreparedSpeechFor(
    controller: TtsController,
    messageIdHex: String,
    projectionId: String?,
): PreparedSpeechMessage? =
    synchronized(controller) {
        controller
            .queuedMessagesSnapshot()
            .firstOrNull { it.messageIdHex == messageIdHex && it.projectionId == projectionId }
            ?.prepared
    }

/** One active session's exact renderer coordinates, never a newly resolved profile projection. */
internal fun resolvePresentationEntryFor(
    controller: TtsController,
    sessionId: Long,
    messageIdHex: String,
    projectionId: String,
    sourceText: String?,
): TtsSpeakableEntry? =
    synchronized(controller) {
        val current = controller.state.value
        val matchesPassage =
            current.sessionId == sessionId &&
                current.passage?.messageIdHex == messageIdHex &&
                current.passage?.projectionId == projectionId
        if (!matchesPassage) {
            null
        } else {
            controller
                .queuedMessagesSnapshot()
                .firstOrNull { it.messageIdHex == messageIdHex && it.projectionId == projectionId }
                ?.presentationEntry
                ?.takeIf { sourceText != null && it.sourceText == sourceText }
        }
    }
