package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.GENERATION_RESTART_DELAY_MILLIS
import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.MAX_RETAINED_CALLER_AUDIO_RETRIES
import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.MAX_SESSION_MILLIS

// One generation's start is a single ownership-checked sequence.

/** Starts one bounded recognizer generation while retaining logical-session ownership. */
@Suppress("ReturnCount", "LongMethod", "CyclomaticComplexMethod")
internal fun ConversationDictationController.startRecognition(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    if (state.sessionId != sessionId) return
    if (!finishRequested && captureDeadlineReached()) {
        failOrRetainTranscript(sessionId, target, ConversationDictationFailure.TimedOut)
        return
    }
    // The target can go away during any wait before the next request of a finished recording.
    if (finishRequested && !canContinueInto(target)) return endWithoutTarget(sessionId, target)
    clearRecognitionGeneration(cancel = false)
    if (finishRequested && stopForSilencedCapture(sessionId, target, takeCaptureEnd(sessionId))) return
    if (!ensureDurableSession(sessionId, target)) return
    if (deferRecognitionUntilTeardownSettles(sessionId, target)) return
    if (abortUnavailableFreshReplyRetry(sessionId, target)) return
    restart.freshReplyRetryFailure = null
    if (!finishRequested && microphone.heldByOtherSession(sessionId)) {
        // A replaced session's asynchronous recorder close has not returned yet.
        // Never reuse its microphone or focus lease for a different target. A drain generation
        // opens no microphone, so a follow-up recording beside it is not a conflict.
        fail(sessionId, target, ConversationDictationFailure.MicrophoneInUse)
        return
    }
    // Drain generations use sealed PCM; reacquiring capture would replace their drain deadline.
    if (!microphone.held && !finishRequested) {
        if (!microphone.acquire(sessionId)) {
            fail(sessionId, target, ConversationDictationFailure.MicrophoneInUse)
            return
        }
        val preparationFailure = runCatching { onBeforeRecognition(target) }.exceptionOrNull()
        if (preparationFailure != null) {
            fail(
                sessionId,
                target,
                if (preparationFailure is ConversationDictationAudioFocusDenied) {
                    ConversationDictationFailure.AudioFocusUnavailable
                } else {
                    ConversationDictationFailure.Unknown
                },
            )
            return
        }
        val captureDeadline =
            captureDeadlineElapsedMillis ?: (elapsedRealtime() + MAX_SESSION_MILLIS).also {
                captureDeadlineElapsedMillis = it
            }
        armSessionTimeout(sessionId, (captureDeadline - elapsedRealtime()).coerceAtLeast(0L), "capture") {
            when (state) {
                is ConversationDictationState.Starting,
                is ConversationDictationState.Listening,
                is ConversationDictationState.Processing,
                -> stop()
                else -> failOrRetainTranscript(sessionId, target, ConversationDictationFailure.TimedOut)
            }
        }
    }
    val generationId = generation.begin()
    val generationStartedAtElapsedMillis = elapsedRealtime()
    restart.shortSettle.noteGenerationStart(generationStartedAtElapsedMillis, restart.lastTeardownAtElapsedMillis)
    conversationDictationDiagnostic("event=recognizer_generation_start generation=$generationId")
    finishTiming.generationStarted(generationStartedAtElapsedMillis, recognition.secondHearing.inProgress)
    state = ConversationDictationState.Starting(sessionId, target)
    armStartupTimeout(sessionId, target, generationId, generationStartedAtElapsedMillis)
    val listener =
        object : ConversationDictationRecognitionListener {
            /** Promotes only the current generation from starting to listening. */
            override fun onReady() {
                conversationDictationDiagnostic(
                    "event=callback_ready generation=$generationId " +
                        "elapsed_ms=${elapsedRealtime() - generationStartedAtElapsedMillis}",
                )
                if (!owns(sessionId, generationId, callback = true)) return
                if (state is ConversationDictationState.Processing && recognitionDeadlines.isDraining(sessionId)) {
                    // Send can seal capture before provider readiness; keep draining after its acknowledgment.
                    unresolvedRecognitionFailure = null
                    generation.ready(elapsedRealtime())
                    return
                }
                if (state !is ConversationDictationState.Starting) {
                    return
                }
                unresolvedRecognitionFailure = null
                enterListening(sessionId, target, generation.ready(elapsedRealtime()))
                armLiveAnswerTimeout(sessionId, target, generationId)
            }

            /** Records speech only for the generation that still owns the session. */
            override fun onBeginningOfSpeech() {
                conversationDictationDiagnostic("event=callback_beginning_of_speech generation=$generationId")
                if (!owns(sessionId, generationId, callback = true)) return
                generation.markSpeech()
                unresolvedRecognitionFailure = null
                if (generation.callerAudioEndpointingActive) {
                    // Provider callbacks can lag White Noise-owned capture by an entire chunk.
                    // Keep endpointing tied to current PCM activity instead of disarming it here.
                    armSilenceDeadline(sessionId, target)
                } else {
                    silenceTimeoutHandle?.cancel()
                    silenceTimeoutHandle = null
                    silenceDeadlineElapsedMillis = null
                }
            }

            /** Moves the owned generation into bounded final-result processing. */
            override fun onEndOfSpeech() {
                conversationDictationDiagnostic("event=callback_end_of_speech generation=$generationId")
                if (!owns(sessionId, generationId, callback = true)) return
                finishProviderOwnedCapture(sessionId)
                when {
                    state is ConversationDictationState.Starting ||
                        state is ConversationDictationState.Listening -> {
                        enterGenerationProcessing(sessionId, target, generationId)
                    }
                }
            }

            /** Commits an owned final segment and either finishes or schedules the next generation. */
            override fun onResult(transcript: String?) {
                conversationDictationDiagnostic(
                    "event=callback_result generation=$generationId has_text=${!transcript.isNullOrBlank()} " +
                        "elapsed_ms=${elapsedRealtime() - generationStartedAtElapsedMillis}",
                )
                if (!owns(sessionId, generationId, callback = true)) return
                // Some providers skip onEndOfSpeech. A terminal result still ends their
                // microphone capture before the next generation or transcript delivery.
                finishProviderOwnedCapture(sessionId)
                if (!runCatching(platform::pinnedProviderStillAvailable).getOrDefault(false)) {
                    failOrRetainTranscript(sessionId, target, ConversationDictationFailure.ProviderUnavailable)
                    return
                }
                val recognized = transcript?.trim().orEmpty()
                if (hasNoWords(recognized)) return onError(ConversationDictationFailure.NoSpeech)
                unresolvedRecognitionFailure = null
                if (retainUnheardReplay(sessionId, target, recognized)) return
                if (hearAgainWhenThin(sessionId, target, recognized)) return
                val currentSession = generation.session
                val request = currentSession?.callerAudioRequest()
                if (request != null && !recognition.canAccept(request.replacedSpanId)) {
                    failWithRetainedCallerAudio(sessionId, target, ConversationDictationFailure.Unknown)
                    return
                }
                val settlement =
                    if (request != null) currentSession.acknowledgeCallerAudio(recognized) else null
                if (currentSession?.usesCallerAudioCapture() == true &&
                    if (request != null) settlement == null else currentSession.acknowledgeCallerAudio() != true
                ) {
                    failAfterUnsettledResult(sessionId, target, request, recognized)
                    return
                }
                generation.markProviderEnded()
                clearRecognitionGeneration(cancel = false)
                val wasHearingAgain = recognition.secondHearing.inProgress
                if (settlement != null) {
                    if (!recognition.accept(settlement, currentSession)) {
                        retainUnacceptedSettlement(sessionId, target, wasHearingAgain)
                        return
                    }
                    resetAcceptedRecognitionState()
                } else {
                    commitSegment(recognized)
                }
                finishTiming.result(elapsedRealtime(), request?.chunk?.lastSampleExclusive)
                val endedSecondHearing = wasHearingAgain && !recognition.secondHearing.inProgress
                goOnAfterResult(sessionId, target, "result", endedSecondHearing)
            }

            /** A dead recorder requires explicit sealed-audio recovery, without acquiring another microphone. */
            override fun onCallerAudioFailure(
                failure: ConversationDictationCallerAudioFailure,
                acknowledge: () -> Boolean,
            ) {
                if (!owns(sessionId, generationId, callback = true) || !acknowledge()) return
                reportCallerAudioFailure(sessionId, target, failure, ::handleError)
            }

            override fun onError(error: ConversationDictationFailure) = handleError(error, providerEnded = true)

            /** Applies retry or terminal-failure policy only to the current generation. */
            private fun handleError(
                error: ConversationDictationFailure,
                providerEnded: Boolean,
            ) {
                conversationDictationDiagnostic(
                    "event=callback_error generation=$generationId failure=${error.name} " +
                        "elapsed_ms=${elapsedRealtime() - generationStartedAtElapsedMillis}",
                )
                if (!owns(sessionId, generationId, callback = true)) return
                finishProviderOwnedCapture(sessionId)
                val readyAt = generation.readyAtElapsedMillis
                val failure = resolvedFailure(error)
                if (!owns(sessionId, generationId)) return
                val elapsedMillis = elapsedRealtime() - generationStartedAtElapsedMillis
                if (recycleIdleCallerAudioGeneration(sessionId, target, error, elapsedMillis)) return
                if (providerEnded) generation.markProviderEnded()
                // Only the provider's own disconnect can mean its previous instance had not unbound yet.
                val shortSettleDisconnect = providerEnded && restart.shortSettle.takeShortSettleDisconnect(error)
                unresolvedRecognitionFailure = failure
                val currentSession = generation.session
                if (error.isEmptyRecognition && settleEmptyResult(sessionId, target, currentSession, failure)) {
                    return
                }
                val callerAudioPending =
                    currentSession?.usesCallerAudioCapture() == true || callerAudioHasPendingOr(false)
                val resolution =
                    recognition.resolveFailure(
                        ConversationDictationRecognitionCoordinator.FailureInput(
                            session = currentSession,
                            empty = error.isEmptyRecognition,
                            recordingOpen = !finishRequested && !platform.callerAudioCaptureEnded(),
                            callerAudioPending = callerAudioPending,
                            countInputRetry = countsAudioRetry(error, failure, shortSettleDisconnect, currentSession),
                            capacityFailure = failure.hasProviderCapacityBackoff,
                            maxRetries = MAX_RETAINED_CALLER_AUDIO_RETRIES,
                            allowsSecondHearing = finishTiming.allowsSecondHearing,
                        ),
                    )
                if (resolution ==
                    ConversationDictationRecognitionCoordinator.FailureResolution.ConfirmedSilence
                ) {
                    advancePastConfirmedSilentCallerAudio(sessionId, target)
                    return
                }
                if (resolution == ConversationDictationRecognitionCoordinator.FailureResolution.Exhausted) {
                    reportExhaustedAudioRetry(sessionId, target, failure)
                    return
                }
                val retained = resolution as ConversationDictationRecognitionCoordinator.FailureResolution.Retained
                if (retained.inPieces) {
                    restart.recordingRetries.reset()
                    renewCallerAudioDrainTimeout(sessionId, target)
                }
                val stillPending =
                    retained.requeued || runCatching(platform::callerAudioHasPending).getOrDefault(false)
                if (finishRequested) {
                    if (stillPending && failure.canRetryRetainedCallerAudio) {
                        clearRecognitionGeneration(cancel = false)
                        retryRetainedCallerAudioOrFail(sessionId, target, failure)
                    } else {
                        failOrRetainTranscript(sessionId, target, failure)
                    }
                    return
                }
                if (error.isEmptyRecognition ||
                    error == ConversationDictationFailure.PermissionDenied ||
                    error == ConversationDictationFailure.ProviderDisconnected
                ) {
                    clearRecognitionGeneration(cancel = false)
                }
                when {
                    error.isEmptyRecognition -> restartAfterNoSpeech(sessionId, target, readyAt, retained.requeued)
                    error == ConversationDictationFailure.PermissionDenied ->
                        recoverPermissionFailure(sessionId, target)
                    shortSettleDisconnect ->
                        scheduleRestart(sessionId, target, GENERATION_RESTART_DELAY_MILLIS, "short_settle_disconnect")
                    error == ConversationDictationFailure.ProviderDisconnected ->
                        recoverProviderDisconnect(sessionId, target)
                    else -> recoverRecordingOrFail(sessionId, target, failure)
                }
            }
        }
    runCatching {
        val session = platform.createSession(target, listener).also(generation::attach)
        if (finishRequested && platform.followUpCaptureSupported()) {
            session.startWithCallerAudio()
        } else {
            session.start()
        }
        if (owns(sessionId, generationId) && session.usesCallerAudioCapture()) {
            noteCallerAudioStarted(sessionId, target, generationId, generationStartedAtElapsedMillis)
        }
    }.onFailure { error -> recoverStartOrFail(sessionId, target, error) }
}

/** Reports an interruption already sealed by the recorder before retiring the failed recognition generation. */
private fun ConversationDictationController.reportExhaustedAudioRetry(
    sessionId: Long,
    target: ConversationDictationTarget,
    failure: ConversationDictationFailure,
) {
    conversationDictationDiagnostic(
        "event=caller_audio_retry_exhausted failure=${failure.name} " +
            "attempts=${recognition.failureAttempts} action=retain",
    )
    if (!stopForSilencedCapture(sessionId, target, takeCaptureEnd(sessionId))) {
        failWithRetainedCallerAudio(sessionId, target, failure)
    }
}

/** Live second hearings share one piece budget across settled blanks and retryable provider errors. */
private fun ConversationDictationController.countsAudioRetry(
    error: ConversationDictationFailure,
    resolved: ConversationDictationFailure,
    shortSettleDisconnect: Boolean,
    session: ConversationDictationRecognitionSession?,
): Boolean {
    val secondHearing = recognition.secondHearing
    // Closing a partial feed requeues its request before the terminal callback, but keeps its chunk ID.
    val splitPieceClaimed =
        session?.callerAudioRequest()?.chunk?.let(secondHearing::isPiece)
            ?: (secondHearing.inProgress && session?.callerAudioChunkId() != null)
    val waitForUnbind = shortSettleDisconnect && !splitPieceClaimed
    return when {
        waitForUnbind -> false
        !finishRequested && recognition.secondHearing.inProgress ->
            error.isEmptyRecognition || canRetryWhileRecording(resolved)
        else -> (finishRequested || error.isEmptyRecognition) && resolved.canRetryRetainedCallerAudio
    }
}

/** An unsettled result can still supply copyable words if the reply's chat has been removed. */
private fun ConversationDictationController.failAfterUnsettledResult(
    sessionId: Long,
    target: ConversationDictationTarget,
    request: ConversationDictationAudioRequest?,
    text: String,
) {
    if (validateWithUnsettledSplitWords(sessionId, target, request, text, ConversationDictationFailure.Unknown)) return
    failWithRetainedCallerAudio(
        sessionId,
        target,
        ConversationDictationFailure.Unknown,
        recognition.provisionalTranscript(request, text),
    )
}

/** Preserves a result only for removal while the reachable chat retains its original words and PCM for Retry. */
private fun ConversationDictationController.validateWithUnsettledSplitWords(
    sessionId: Long,
    target: ConversationDictationTarget,
    request: ConversationDictationAudioRequest?,
    text: String,
    failure: ConversationDictationFailure,
): Boolean {
    if (!finishRequested || !recognition.secondHearing.inProgress) return false
    val copyable = recognition.provisionalTranscript(request, text, includeUnsettledSplitWords = true)
    return validateDeletedReplyRecovery(sessionId, target, copyable) {
        failWithRetainedCallerAudio(sessionId, target, failure, recognition.provisionalTranscript(request, text))
    }
}

/** Reads an Android result that reached the completion barrier before its pipe failed. */
private fun ConversationDictationController.recoverEarlySplitResultAfterReplyDeletion(
    sessionId: Long,
    target: ConversationDictationTarget,
    failure: ConversationDictationCallerAudioFailure,
): Boolean {
    if (!failure.pipeOnly || !finishRequested || !recognition.secondHearing.inProgress) return false
    val session = generation.session ?: return false
    val text =
        session.resultAwaitingAudioSettlement()?.trim()?.takeIf { conversationDictationLetterCount(it) > 0f }
            ?: return false
    return validateWithUnsettledSplitWords(
        sessionId,
        target,
        session.callerAudioRequest(),
        text,
        failure.recognitionFailure,
    )
}

/**
 * Settles a failure of White Noise's own audio path. When the pipe broke and the provider has named a cause meanwhile,
 * that cause is reported instead, because only it tells whether another request can help. A provider that stops reading
 * beside a running recording is one that does not answer, not one that went away, so it uses up a timeout.
 */
private fun ConversationDictationController.reportCallerAudioFailure(
    sessionId: Long,
    target: ConversationDictationTarget,
    failure: ConversationDictationCallerAudioFailure,
    report: (error: ConversationDictationFailure, providerEnded: Boolean) -> Unit,
) {
    if (recoverEarlySplitResultAfterReplyDeletion(sessionId, target, failure)) return
    if (stopForSilencedCapture(sessionId, target, failure)) return
    if (!failure.pipeOnly && goOnWithoutRecorder(sessionId)) return
    if (failure.endsRecording) {
        failOrRetainTranscript(sessionId, target, failure.recognitionFailure)
        return
    }

    fun reportOwnFailure() =
        if (failure == ConversationDictationCallerAudioFailure.PipeStalled && !finishRequested) {
            expireRecognition(sessionId, target)
        } else {
            report(failure.recognitionFailure, false)
        }
    val causeTaken =
        failure.pipeOnly &&
            generation.session?.takeReportedFailure { cause ->
                // An empty result names no cause, and the audio behind it was not heard completely.
                if (cause.isEmptyRecognition) reportOwnFailure() else report(cause, true)
            } == true
    if (!causeTaken) reportOwnFailure()
}

/** Lets Android finish unbinding before any logical session creates a replacement recognizer. */
internal fun ConversationDictationController.deferRecognitionUntilTeardownSettles(
    sessionId: Long,
    target: ConversationDictationTarget,
): Boolean {
    val settleMillis = restart.shortSettle.teardownSettleMillis(sessionId, finishing = finishRequested)
    val releasedAt = restart.lastTeardownAtElapsedMillis ?: (elapsedRealtime() - settleMillis)
    val delayMillis = (settleMillis - (elapsedRealtime() - releasedAt)).coerceAtLeast(0L)
    if (delayMillis == 0L) return false
    finishTiming.settleWait(delayMillis)
    cancelPendingRestart()
    state = ConversationDictationState.Starting(sessionId, target)
    val scheduledRestartId = restart.reserve()
    conversationDictationDiagnostic("event=recognizer_restart_scheduled reason=teardown delay_ms=$delayMillis")
    restart.install(
        scheduledRestartId,
        scheduleTimeout(delayMillis) {
            if (
                state.sessionId == sessionId &&
                state is ConversationDictationState.Starting &&
                restart.consume(scheduledRestartId)
            ) {
                if (finishRequested) {
                    if (runCatching(platform::callerAudioHasPending).getOrDefault(false)) {
                        startRecognition(sessionId, target)
                    } else {
                        finalizeAccumulatedTranscript(sessionId, target)
                    }
                } else {
                    resumeRecognitionAfterDelay(sessionId, target)
                }
            }
        },
    )
    return true
}

/** Retires the generation whose silent chunk was released, then goes on with the audio recorded after it. */
internal fun ConversationDictationController.advancePastConfirmedSilentCallerAudio(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    if (unresolvedRecognitionFailure?.isEmptyRecognition == true) unresolvedRecognitionFailure = null
    clearRecognitionGeneration(cancel = false)
    conversationDictationDiagnostic("event=caller_audio_silence_acknowledged action=advance")
    recognition.resetFailure()
    restart.recordingRetries.reset()
    renewCallerAudioDrainTimeout(sessionId, target)
    when {
        runCatching(platform::callerAudioHasPending).getOrDefault(false) ->
            startRecognition(sessionId, target)
        finishRequested -> finalizeAccumulatedTranscript(sessionId, target)
        else -> scheduleRestart(sessionId, target, GENERATION_RESTART_DELAY_MILLIS, "no_speech_advanced")
    }
}

/**
 * Releases a capture-side silent final chunk after Send or Paste when recognized text already exists.
 *
 * Digital-zero PCM can settle locally. A nonzero quiet chunk needs evidence of delivery to the reader.
 * A final chunk that may hold speech keeps the bounded retry and retained-audio recovery path.
 * Returns true when the chunk was released and the transcript continues to delivery.
 */
@Suppress("ReturnCount")
internal fun ConversationDictationController.dropSilentFinalTail(
    sessionId: Long,
    target: ConversationDictationTarget,
    session: ConversationDictationRecognitionSession?,
    failure: ConversationDictationFailure,
): Boolean {
    if (!finishRequested || accumulatedTranscript.isBlank() || session == null) return false
    if (!runCatching(session::callerAudioIsFinalChunk).getOrDefault(false)) return false
    if (runCatching(session::callerAudioContainsSpeech).getOrNull() != false) return false
    val chunk = session.callerAudioRequest()?.chunk
    if (chunk != null && recognition.hasHeldPiece(chunk.chunkId)) return false
    // Capture-side quietness alone cannot excuse any nonzero audio the provider may have missed.
    if (chunk != null && !session.callerAudioConsumedAll() && chunk.pcm.any { it != 0.toByte() }) return false
    if (!runCatching(session::acknowledgeCallerAudio).getOrDefault(false)) return false
    if (chunk != null && !recognition.settledThrough(chunk.lastSampleExclusive, session)) {
        failWithRetainedCallerAudio(sessionId, target, ConversationDictationFailure.NoSpeech)
        return true
    }
    conversationDictationDiagnostic("event=caller_audio_tail_dropped failure=${failure.name} reason=silence")
    unresolvedRecognitionFailure = null
    advancePastConfirmedSilentCallerAudio(sessionId, target)
    return true
}

/** Keeps the logical session fenced while every captured chunk is recognized exactly once. */
internal fun ConversationDictationController.continueOrFinalizeCallerAudioDrain(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    // Reaching this helper means the previous chunk was resolved or there was no owned chunk.
    // Keep the recovery budget local to the next pending chunk instead of leaking it across the drain.
    recognition.resetFailure()
    renewCallerAudioDrainTimeout(sessionId, target)
    if (runCatching(platform::callerAudioHasPending).getOrDefault(false)) {
        startRecognition(sessionId, target)
    } else {
        finalizeAccumulatedTranscript(sessionId, target)
    }
}
