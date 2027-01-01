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
    if (conversationDictationLetterCount(recognized) == 0f) return false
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
    val updateVoiceLevel = replay == null || replay == ConversationDictationReplayWords.Extended
    if (updateVoiceLevel) recognition.voiceLevel = voice.referenceAfter(recognition.voiceLevel)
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

/** Retains new audio that remains above the room-noise limit when a replay brings no new words. */
@Suppress("ReturnCount")
internal fun ConversationDictationController.retainUnheardReplay(
    sessionId: Long,
    target: ConversationDictationTarget,
    recognized: String,
): Boolean {
    if (!finishRequested) return false
    val session = generation.session ?: return false
    val request = session.callerAudioRequest() ?: return false
    val previous = recognition.recognizedSpans.lastOrNull()?.takeIf { it.id == request.replacedSpanId }
    if (previous == null || conversationDictationLetterCount(previous.text) == 0f) return false
    val replay = compareConversationDictationReplayWords(previous.text, recognized)
    if (replay == ConversationDictationReplayWords.Extended) return false
    if (!hasAboveRoomReplayAudio(request.chunk.pcm, recognition.voiceLevel)) return false
    generation.markProviderEnded()
    // Retry should hear the unresolved audio with what came next, without repeating the earlier words.
    if (session.callerAudioFullyFed()) session.retryCallerAudioWithFollowingAudio()
    failWithRetainedCallerAudio(sessionId, target, ConversationDictationFailure.NoSpeech)
    return true
}

/** Measures new audio against the recognized voice. A short tail can consist entirely of speech. */
private fun hasAboveRoomReplayAudio(
    pcm: ByteArray,
    voiceLevel: Float,
): Boolean {
    var aboveRoomBytes = 0
    for (start in pcm.indices step REPLAY_LEVEL_WINDOW_BYTES) {
        val end = minOf(start + REPLAY_LEVEL_WINDOW_BYTES, pcm.size)
        val peak = conversationDictationPcm16Peak(pcm, start, end)
        aboveRoomBytes = if (conversationDictationIsRoomNoise(peak, voiceLevel)) 0 else aboveRoomBytes + end - start
        if (aboveRoomBytes >= DICTATION_LEVEL_FRAME_BYTES) return true
    }
    return false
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

/** Keeps the audio and recognized words when the provider result leaves a gap, after checking the original target. */
internal fun ConversationDictationController.retainUnacceptedSettlement(
    sessionId: Long,
    target: ConversationDictationTarget,
    wasHearingAgain: Boolean,
) {
    val justHeardAgainWithAudioPending = wasHearingAgain && callerAudioHasPendingOr(false)
    if (!canContinueInto(target, justHeardAgainWithAudioPending)) {
        endWithoutTarget(sessionId, target)
        return
    }
    val failure =
        if (recognition.secondHearing.deferredPiece?.retrying == true) {
            ConversationDictationFailure.NoSpeech
        } else {
            ConversationDictationFailure.Unknown
        }
    failWithRetainedCallerAudio(sessionId, target, failure)
}

private const val MILLIS_PER_SECOND = 1_000L

/** Check 25 ms windows so a short click cannot account for 100 ms of sustained sound. */
private const val REPLAY_LEVEL_WINDOW_BYTES = DICTATION_LEVEL_FRAME_BYTES / 4
