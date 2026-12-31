package dev.ipf.whitenoise.android.audio

/** About a minute in all. The recording goes on and its audio waits in the buffer. */
private val RECORDING_RETRY_DELAYS_MILLIS = longArrayOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L)

/** A service that never answers already used up a long limit, so it gets fewer attempts. */
private const val MAX_RECORDING_TIMEOUT_RETRIES = 2

/** A recorder that dies while no provider listens has nobody to tell, so a longer wait looks after it. */
private const val RECORDER_CHECK_MILLIS = 1_000L

/** The speech service failed, but White Noise's own recorder is not affected by that. */
private val ConversationDictationController.recordsBesideProvider: Boolean
    get() = !finishRequested && generation.callerAudioEndpointingActive

/**
 * Asks the speech service again later while the microphone keeps recording, or ends the take when that cannot help.
 * One accepted result or confirmed silence starts a new budget. All audio stays queued in either case.
 */
internal fun ConversationDictationController.recoverRecordingOrFail(
    sessionId: Long,
    target: ConversationDictationTarget,
    failure: ConversationDictationFailure,
    stopProvider: Boolean = false,
) {
    val retry = recordsBesideProvider && canRetryWhileRecording(failure)
    val delayMillis =
        if (retry) {
            restart.recordingRetries.nextDelay(
                RECORDING_RETRY_DELAYS_MILLIS,
                maxTimeouts = MAX_RECORDING_TIMEOUT_RETRIES,
                timedOut = failure == ConversationDictationFailure.TimedOut,
            )
        } else {
            null
        }
    if (delayMillis == null) {
        failOrRetainTranscript(sessionId, target, failure)
        return
    }
    clearRecognitionGeneration(cancel = stopProvider)
    conversationDictationDiagnostic(
        "event=recognizer_restart_scheduled reason=recording failure=${failure.name} delay_ms=$delayMillis",
    )
    // The recording is still listening during the wait. Every new state posts the notification again, so only one.
    state = ConversationDictationState.Listening(sessionId, target, startedAtElapsedMillis = elapsedRealtime())
    waitWhileRecording(sessionId, target, delayMillis)
    armSilenceDeadline(sessionId, target)
}

/** Setup problems need the user. A bare server error may pass, and each retry checks the installed service again. */
private fun ConversationDictationController.canRetryWhileRecording(failure: ConversationDictationFailure): Boolean =
    when (failure) {
        ConversationDictationFailure.Network,
        ConversationDictationFailure.ProviderDisconnected,
        ConversationDictationFailure.RecognizerBusy,
        ConversationDictationFailure.TimedOut,
        ConversationDictationFailure.Unknown,
        -> true
        ConversationDictationFailure.ProviderUnavailable -> generation.session?.needsSetup() != true
        else -> false
    }

/** Waits in short steps, so that a recorder that ends meanwhile does not have to wait for the next attempt. */
private fun ConversationDictationController.waitWhileRecording(
    sessionId: Long,
    target: ConversationDictationTarget,
    remainingMillis: Long,
) {
    cancelPendingRestart()
    val restartId = restart.reserve()
    val stepMillis = minOf(remainingMillis, RECORDER_CHECK_MILLIS)
    restart.install(
        restartId,
        scheduleTimeout(stepMillis) {
            if (state.sessionId == sessionId && !finishRequested && restart.consume(restartId)) {
                val recorderEnded = runCatching(platform::callerAudioCaptureEnded).getOrDefault(false)
                if (remainingMillis > stepMillis && !recorderEnded) {
                    waitWhileRecording(sessionId, target, remainingMillis - stepMillis)
                } else {
                    // The next generation also reports why a recorder ended.
                    resumeRecognitionAfterDelay(sessionId, target)
                }
            }
        },
    )
}

/** Reports why a request could not start. Only a missing recorder or service is final while recording goes on. */
internal fun ConversationDictationController.recoverStartOrFail(
    sessionId: Long,
    target: ConversationDictationTarget,
    error: Throwable,
) {
    conversationDictationDiagnostic("event=recognizer_start_exception type=${error.javaClass.simpleName}")
    when (error) {
        is ConversationDictationProviderUnavailableException ->
            failOrRetainTranscript(sessionId, target, ConversationDictationFailure.ProviderUnavailable)
        is ConversationDictationCaptureUnavailableException ->
            failOrRetainTranscript(sessionId, target, ConversationDictationFailure.MicrophoneInUse)
        else -> recoverRecordingOrFail(sessionId, target, ConversationDictationFailure.Unknown, stopProvider = true)
    }
}
