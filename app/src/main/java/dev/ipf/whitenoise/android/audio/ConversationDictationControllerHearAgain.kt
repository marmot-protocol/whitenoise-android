package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.SUCCESS_RESULT_RESTART_DELAY_MILLIS

/**
 * Keeps the audio of a transcript that is far too short for the voice in it and recognizes it again in smaller
 * requests.
 *
 * Accepting a transcript deletes its audio, and a recognizer can report success after it stopped in the middle.
 * After Paste, Send or the silence timer this may add only a limited time, and then the first transcript counts.
 * True means the current result was handled here; the first transcript stays in the text until the pieces have at
 * least as many words.
 */
internal fun ConversationDictationController.hearAgainWhenThin(
    sessionId: Long,
    target: ConversationDictationTarget,
    recognized: String,
): Boolean {
    val session = generation.session
    val request = session?.callerAudioRequest() ?: return false
    val pcm = request.chunk.pcm
    val voice = conversationDictationVoice(pcm) ?: return false
    val previous =
        recognition.recognizedSpans
            .lastOrNull()
            ?.takeIf { it.id == request.replacedSpanId }
            ?.text
    val replay = previous?.let { compareConversationDictationReplayWords(it, recognized) }
    if (replay == ConversationDictationReplayWords.Unchanged) return false
    // A correction alone can come from older audio. A longer reading can include newly quiet speech.
    val updateVoiceLevel =
        when {
            voice.level > 0f -> true
            replay == null -> conversationDictationLetterCount(recognized) > 0f
            else -> replay == ConversationDictationReplayWords.Extended
        }
    if (updateVoiceLevel) recognition.voiceLevel = voice.level
    if (!voice.saysMoreThan(recognized)) return false
    val milliseconds = pcm.size / 2L * MILLIS_PER_SECOND / CALLER_AUDIO_SAMPLE_RATE_HZ
    val requeued = finishTiming.allowsSecondHearing && recognition.hearAgainInPieces(session, recognized)
    conversationDictationDiagnostic(
        "event=thin_result audio_ms=$milliseconds action=${if (requeued) "hear_again" else "accept"}",
    )
    if (requeued) {
        generation.markProviderEnded()
        clearRecognitionGeneration(cancel = false)
        resetAcceptedRecognitionState()
        goOnAfterResult(sessionId, target, "hear_again")
    }
    return requeued
}

/** A replay that repeats only the earlier words cannot settle newer audio that may contain speech. */
internal fun ConversationDictationController.retainUnheardReplay(
    sessionId: Long,
    target: ConversationDictationTarget,
    recognized: String,
): Boolean {
    if (!finishRequested) return false
    val request = generation.session?.callerAudioRequest() ?: return false
    val previous = recognition.recognizedSpans.lastOrNull()?.takeIf { it.id == request.replacedSpanId }
    if (previous == null || conversationDictationLetterCount(previous.text) == 0f) return false
    val repeatsWords =
        compareConversationDictationReplayWords(previous.text, recognized) == ConversationDictationReplayWords.Unchanged
    val peak = conversationDictationPcm16Peak(request.chunk.pcm)
    if (!repeatsWords || conversationDictationIsRoomNoise(peak, recognition.voiceLevel)) return false
    generation.markProviderEnded()
    failWithRetainedCallerAudio(sessionId, target, ConversationDictationFailure.NoSpeech)
    return true
}

/**
 * Whether [recognized] is no text. Punctuation alone is none where words must be in the audio: in a piece, in a request
 * with much voice, and where it would replace words of the same audio. Elsewhere it can be all that was said.
 */
internal fun ConversationDictationController.hasNoWords(recognized: String): Boolean {
    if (recognized.isBlank() || conversationDictationLetterCount(recognized) > 0f) return recognized.isBlank()
    val session = generation.session ?: return false
    if (session.usesCallerAudioCapture() && !session.callerAudioFullyFed()) return true
    val request = session.callerAudioRequest() ?: return false
    val replaced = recognition.recognizedSpans.lastOrNull()?.takeIf { it.id == request.replacedSpanId }
    return (replaced != null && conversationDictationLetterCount(replaced.text) > 0f) ||
        recognition.secondHearing.isPiece(request.chunk) ||
        request.hasEnoughVoiceForWords()
}

/**
 * Ends the dictation when an empty answer leaves audio whose chat, reply or edit is gone, or lets a silent end of the
 * recording go. True means that nothing is left to do for this answer.
 */
internal fun ConversationDictationController.settleEmptyResult(
    sessionId: Long,
    target: ConversationDictationTarget,
    session: ConversationDictationRecognitionSession?,
    failure: ConversationDictationFailure,
): Boolean {
    val ends = callerAudioHasPendingOr(false) && !canContinueInto(target)
    if (ends) endWithoutTarget(sessionId, target)
    return ends || dropSilentFinalTail(sessionId, target, session, failure)
}

/** Goes on with the audio that waits after an answer, unless the chat, reply or edit it was for is gone. */
internal fun ConversationDictationController.goOnAfterResult(
    sessionId: Long,
    target: ConversationDictationTarget,
    reason: String,
    endedSecondHearing: Boolean = false,
) = when {
    !canContinueInto(target, endedSecondHearing && callerAudioHasPendingOr(false)) ->
        endWithoutTarget(sessionId, target)
    finishRequested -> continueOrFinalizeCallerAudioDrain(sessionId, target)
    else -> scheduleRestart(sessionId, target, SUCCESS_RESULT_RESTART_DELAY_MILLIS, reason)
}

private const val MILLIS_PER_SECOND = 1_000L
