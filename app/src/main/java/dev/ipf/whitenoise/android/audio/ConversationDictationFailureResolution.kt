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
    val request = session?.callerAudioRequest()
    val chunk = request?.chunk
    val piece = chunk?.takeIf(secondHearing::isPiece)
    val heardInFull = input.heardInFull
    val unheardVoice = input.empty && secondHearing.hasUnheardVoice(request)
    val settled =
        session?.takeIf { heardInFull }?.let {
            settleWithoutWords(it, piece, input, split = unheardVoice && input.allowsSecondHearing)
        }
    if (settled != null) return settled
    val exhausted =
        input.callerAudioPending &&
            input.countInputRetry &&
            recordFailure(
                session?.callerAudioChunkId(),
                session?.callerAudioRequestVersion(),
                input.capacityFailure,
                fullyFedBlank = heardInFull,
            ) > input.maxRetries
    val quiet =
        session
            ?.takeIf { piece == null && canGoWithoutWords(input, unheardVoice, exhausted) }
            ?.let { releaseQuietAudio(it, input.recordingOpen) }
    return when {
        quiet != null -> quiet
        exhausted -> giveUp(input, piece)
        else -> {
            val requeued = requeue(session, input.empty, keepBoundaries = piece != null || unheardVoice)
            FailureResolution.Retained(requeued)
        }
    }
}

/**
 * The last attempt is spent. A voiced piece can settle when the first transcript fills its place. After capture,
 * a steady piece settles only if it meets the room-noise limit. All other audio waits for Retry.
 */
private fun ConversationDictationRecognitionCoordinator.giveUp(
    input: FailureInput,
    piece: ConversationDictationAudioChunk?,
): FailureResolution {
    if (piece == null || !input.heardInFull || fullyFedBlanks <= input.maxRetries) return FailureResolution.Exhausted
    val session = input.session ?: return FailureResolution.Exhausted
    if (hasHeldPiece(piece.chunkId)) return FailureResolution.Exhausted
    val finishedSteady = !input.recordingOpen && piece.isSteadyNoise()
    return when {
        finishedSteady && !secondHearing.endsAt(piece.lastSampleExclusive) -> holdSteadyPiece(session, piece)
        finishedSteady && !canGoWithoutWords(input) -> FailureResolution.Exhausted
        else -> settleLastAttempt(input, session, piece)
    }
}

/** Fills a piece from the first hearing or releases proven quiet audio before leaving the piece for Retry. */
private fun ConversationDictationRecognitionCoordinator.settleLastAttempt(
    input: FailureInput,
    session: ConversationDictationRecognitionSession,
    piece: ConversationDictationAudioChunk,
): FailureResolution {
    val filled = secondHearing.takeIf { it.deferredPieces.isEmpty() }?.missedPiece(recognizedSpans)
    val covered =
        filled != null ||
            (
                canGoWithoutWords(input, unheardVoice = input.recordingOpen, exhausted = true) &&
                    (
                        input.recordingOpen ||
                            piece.isSteadyNoise() ||
                            conversationDictationIsSteadyNoiseChange(piece.pcm)
                    )
            )
    val settled =
        if (filled != null && !secondHearing.endsAt(piece.lastSampleExclusive)) {
            filled.takeIf { session.deferCallerAudioPiece() }?.deferPiece(piece.chunkId, recognizedSpans.size)
        } else if (covered && session.acknowledgeBlank(requiresOpenCapture = filled == null && input.recordingOpen)) {
            filled ?: secondHearing.skippedSilence(recognizedSpans.size)
        } else {
            null
        }
    secondHearing = settled ?: return FailureResolution.Exhausted
    return silenceReleased(session, piece)
}

/** Holds an early piece intact so later speech can establish whether it was quiet enough to release. */
private fun ConversationDictationRecognitionCoordinator.holdSteadyPiece(
    session: ConversationDictationRecognitionSession,
    piece: ConversationDictationAudioChunk,
): FailureResolution {
    val peak = conversationDictationPcm16Peak(piece.pcm)
    if (!session.deferCallerAudioPiece()) return FailureResolution.Exhausted
    secondHearing =
        secondHearing
            .skippedSilence(recognizedSpans.size)
            .deferPiece(piece.chunkId, recognizedSpans.size, peak)
    return silenceReleased(session, piece)
}

/** Releases an answered chunk that needs no words, or splits a long one. Null leaves it to the retry budget. */
private fun ConversationDictationRecognitionCoordinator.settleWithoutWords(
    session: ConversationDictationRecognitionSession,
    piece: ConversationDictationAudioChunk?,
    input: FailureInput,
    split: Boolean,
): FailureResolution? {
    val chunk = session.callerAudioRequest()?.chunk
    val retryingVoicedPiece = piece != null && hasHeldPiece(piece.chunkId)
    val captureSilent = session.callerAudioContainsSpeech() == false
    val steadyNoise = piece?.isSteadyNoise() == true && (input.recordingOpen || canGoWithoutWords(input))
    val silent = !retryingVoicedPiece && (captureSilent || steadyNoise)
    return when {
        silent && session.acknowledgeBlank(requiresOpenCapture = !captureSilent && input.recordingOpen) -> {
            if (piece != null) secondHearing = secondHearing.skippedSilence(recognizedSpans.size)
            silenceReleased(session, chunk)
        }
        split && hearAgainInPieces(session, "") -> FailureResolution.Retained(requeued = true, inPieces = true)
        else -> null
    }
}

/**
 * Quiet audio is heard once more together with the words before it, when it was not yet and they are still at hand.
 * After that it is let go. Null means it could not be, so it stays pending like any other audio.
 */
private fun ConversationDictationRecognitionCoordinator.releaseQuietAudio(
    session: ConversationDictationRecognitionSession,
    recordingOpen: Boolean,
): FailureResolution? {
    val chunk = session.callerAudioRequest()?.chunk
    return when {
        replayWithContextOnce(session) -> FailureResolution.Retained(requeued = true)
        session.acknowledgeBlank(requiresOpenCapture = recordingOpen) -> silenceReleased(session, chunk)
        else -> null
    }
}

/** Live-only quiet-audio rules must still apply when the PCM is released. */
private fun ConversationDictationRecognitionSession.acknowledgeBlank(requiresOpenCapture: Boolean): Boolean =
    if (requiresOpenCapture) acknowledgeCallerAudioWhileRecording() else acknowledgeCallerAudio()

/** The released chunk takes its retry budget with it. */
@Suppress("ktlint:standard:function-signature") // One line would pass 120 columns.
private fun ConversationDictationRecognitionCoordinator.silenceReleased(
    session: ConversationDictationRecognitionSession,
    chunk: ConversationDictationAudioChunk?,
): FailureResolution {
    resetFailure()
    val aligned = chunk == null || settledThrough(chunk.lastSampleExclusive, session)
    return if (aligned) FailureResolution.ConfirmedSilence else FailureResolution.Exhausted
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

/** Gives the chunk back for another attempt, keeping the limits of a piece or a long request with unheard voice. */
private fun ConversationDictationRecognitionCoordinator.requeue(
    session: ConversationDictationRecognitionSession?,
    empty: Boolean,
    keepBoundaries: Boolean,
): Boolean =
    when {
        session == null -> false
        !empty || keepBoundaries || session.callerAudioRequest()?.replacedSpanId != null -> session.retryCallerAudio()
        else -> replayWithContextOnce(session) || session.retryCallerAudioWithFollowingAudio()
    }

/**
 * The chunk stays below the level the app counts as speech from start to end, and the provider heard no word in it.
 * Once the recording has ended it must also be far quieter than the voice before it, because nothing follows that
 * could still show a quiet speaker. Possible speech in live audio needs both the full blank budget
 * and a steady room-level change before it can be released.
 */
private fun ConversationDictationRecognitionCoordinator.canGoWithoutWords(
    input: FailureInput,
    unheardVoice: Boolean = false,
    exhausted: Boolean = false,
): Boolean {
    val blanksExhaustedWhileRecording = exhausted && input.recordingOpen && fullyFedBlanks > input.maxRetries
    if (unheardVoice && !blanksExhaustedWhileRecording) return false
    val pcm =
        input.session
            ?.callerAudioRequest()
            ?.chunk
            ?.pcm
    if (pcm == null || !input.heardInFull) return false
    val peak = conversationDictationPcm16Peak(pcm)
    return if (input.recordingOpen) {
        peak < CALLER_AUDIO_SPEECH_PEAK && (!unheardVoice || conversationDictationIsSteadyNoiseChange(pcm))
    } else {
        conversationDictationIsRoomNoise(peak, voiceLevel)
    }
}
