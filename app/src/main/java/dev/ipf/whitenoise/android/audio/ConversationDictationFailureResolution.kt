package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionCoordinator.FailureInput
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionCoordinator.FailureResolution

/**
 * Chooses between letting silence go, another attempt at the same audio, and giving up on it. Every attempt at
 * audible audio counts against one budget, whatever the provider answered.
 */
@Suppress("ktlint:standard:function-signature") // One line would pass 120 columns.
internal fun ConversationDictationRecognitionCoordinator.resolveFailure(
    input: FailureInput,
): FailureResolution {
    val session = input.session
    if (session != null && input.isDigitalSilence() && session.acknowledgeCallerAudio()) return silenceReleased()
    val exhausted =
        input.callerAudioPending &&
            input.countInputRetry &&
            recordFailure(
                session?.callerAudioChunkId(),
                session?.callerAudioRequestVersion(),
                input.capacityFailure,
            ) > input.maxRetries
    val quiet = session?.takeIf { input.recordingOpen && input.isQuiet() }?.let(::releaseQuietAudio)
    return when {
        quiet != null -> quiet
        exhausted -> FailureResolution.Exhausted
        else -> FailureResolution.Retained(requeue(session, input.empty))
    }
}

/**
 * Quiet audio is heard once more together with the words before it, when it was not yet and they are still at hand.
 * After that it is let go. Null means it could not be, so it stays pending like any other audio.
 */
@Suppress("ktlint:standard:function-signature") // One line would pass 120 columns.
private fun ConversationDictationRecognitionCoordinator.releaseQuietAudio(
    session: ConversationDictationRecognitionSession,
): FailureResolution? =
    when {
        replayWithContextOnce(session) -> FailureResolution.Retained(requeued = true)
        session.acknowledgeCallerAudio() -> silenceReleased()
        else -> null
    }

/** The released chunk takes its retry budget with it. */
private fun ConversationDictationRecognitionCoordinator.silenceReleased(): FailureResolution {
    resetFailure()
    return FailureResolution.ConfirmedSilence
}

/** Sends the chunk again behind the recognized audio before it, at most once and never on top of such a replay. */
@Suppress("ktlint:standard:function-signature") // One line would pass 120 columns.
private fun ConversationDictationRecognitionCoordinator.replayWithContextOnce(
    session: ConversationDictationRecognitionSession,
): Boolean {
    val chunkId = session.callerAudioChunkId()
    return chunkId != null &&
        session.callerAudioRequest()?.replacedSpanId == null &&
        tryContextOnce(chunkId) { session.retryCallerAudioWithContext() }
}

/** Gives the chunk back for another attempt, with more audio around it after an empty result. */
private fun ConversationDictationRecognitionCoordinator.requeue(
    session: ConversationDictationRecognitionSession?,
    empty: Boolean,
): Boolean =
    when {
        session == null -> false
        !empty || session.callerAudioRequest()?.replacedSpanId != null -> session.retryCallerAudio()
        else -> replayWithContextOnce(session) || session.retryCallerAudioWithFollowingAudio()
    }

/** The provider finished the whole chunk without finding a word in it. */
private fun FailureInput.heardInFull(): Boolean = empty && session?.callerAudioFullyFed() == true

/** The chunk holds no signal at all, which needs no further proof. */
private fun FailureInput.isDigitalSilence(): Boolean = heardInFull() && session?.callerAudioContainsSpeech() == false

/** The chunk stays below the level the app counts as speech from start to end, and the provider heard no word. */
private fun FailureInput.isQuiet(): Boolean {
    val pcm = session?.callerAudioRequest()?.chunk?.pcm
    return heardInFull() && pcm != null && conversationDictationPcm16Peak(pcm) < CALLER_AUDIO_SPEECH_PEAK
}
