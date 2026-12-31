package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.GENERATION_RESTART_DELAY_MILLIS
import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.MAX_CONSECUTIVE_RAPID_EMPTY_GENERATIONS
import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.ORDINARY_SILENCE_MILLIS
import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.PERMISSION_RETRY_DELAY_MILLIS
import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.PROVIDER_DISCONNECT_RETRY_DELAYS_MILLIS

/** Rechecks target availability, provider availability, and microphone access before a restart. */
@Suppress("ReturnCount") // Keep every revocable precondition in one fail-closed boundary.
private fun ConversationDictationController.verifyRestartPreconditions(
    sessionId: Long,
    target: ConversationDictationTarget,
): Boolean {
    val targetStillAvailable =
        try {
            recognitionTargetAvailable(target)
        } catch (_: RuntimeException) {
            if (state.sessionId == sessionId) {
                failOrRetainTranscript(sessionId, target, ConversationDictationFailure.Unknown)
            }
            return false
        }
    if (state.sessionId != sessionId || finishRequested) return false
    if (!targetStillAvailable) {
        abortSessionPreservingTranscript("target_unavailable")
        return false
    }
    val failure =
        try {
            if (!platform.recognitionAvailable()) {
                ConversationDictationFailure.ProviderUnavailable
            } else {
                recognitionPermissionFailure().takeUnless {
                    it == ConversationDictationFailure.ProviderAccessRejected
                }
            }
        } catch (_: RuntimeException) {
            ConversationDictationFailure.Unknown
        }
    if (state.sessionId != sessionId || finishRequested) return false
    if (failure != null) {
        failOrRetainTranscript(sessionId, target, failure)
        return false
    }
    return true
}

/** Keeps dictation alive through silence and gives requeued split audio its own retry limit. */
internal fun ConversationDictationController.restartAfterNoSpeech(
    sessionId: Long,
    target: ConversationDictationTarget,
    readyAtElapsedMillis: Long?,
    requeued: Boolean,
) {
    if (requeued && recognition.secondHearing.inProgress) {
        scheduleRestart(sessionId, target, GENERATION_RESTART_DELAY_MILLIS, "second_hearing")
        return
    }
    val readyDurationMillis = readyAtElapsedMillis?.let { elapsedRealtime() - it }
    val manualNoSpeech =
        target.finishAfterSilenceMillis == null &&
            unresolvedRecognitionFailure?.isEmptyRecognition == true
    val ordinarySilence = readyDurationMillis != null && readyDurationMillis >= ORDINARY_SILENCE_MILLIS
    // Manual completion keeps the logical session alive through rapid provider empty finals.
    val rapid = !manualNoSpeech && !ordinarySilence
    val maxRapidEmpty = ConversationDictationController.MAX_CONSECUTIVE_RAPID_EMPTY_GENERATIONS
    if (restart.noteNoSpeech(rapid, maxRapidEmpty)) {
        failOrRetainTranscript(
            sessionId,
            target,
            unresolvedRecognitionFailure ?: ConversationDictationFailure.NoSpeech,
        )
        return
    }
    scheduleRestart(sessionId, target, GENERATION_RESTART_DELAY_MILLIS, "no_speech")
}

/** Retries one code-9 denial only after fresh native-mode safety checks. */
internal fun ConversationDictationController.recoverPermissionFailure(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    // Keep retry fencing and failure mapping in one decision.
    if (!verifyRestartPreconditions(sessionId, target)) return
    unresolvedRecognitionFailure = ConversationDictationFailure.ProviderAccessRejected
    if (!restart.takePermissionRetry()) {
        // A service that keeps rejecting an otherwise granted caller cannot serve app-owned
        // capture. Report it here instead of opening the provider's own recognition UI; the
        // failure action offers voice-input settings, which is where a selectable service is
        // chosen, and the composer keeps its own controls throughout.
        failOrRetainTranscript(sessionId, target, ConversationDictationFailure.ProviderAccessRejected)
        return
    }
    scheduleRestart(sessionId, target, PERMISSION_RETRY_DELAY_MILLIS, "permission")
}

/** A provider's code 9 does not mean White Noise lacks its own microphone grant. */
internal fun ConversationDictationController.recognitionPermissionFailure(): ConversationDictationFailure =
    try {
        when (platform.microphoneAccess()) {
            ConversationDictationMicrophoneAccess.Granted -> ConversationDictationFailure.ProviderAccessRejected
            ConversationDictationMicrophoneAccess.RuntimePermissionRequired ->
                ConversationDictationFailure.PermissionDenied
            ConversationDictationMicrophoneAccess.AppOpDenied ->
                ConversationDictationFailure.PermissionPermanentlyDenied
            ConversationDictationMicrophoneAccess.MicrophoneMuted -> ConversationDictationFailure.MicrophoneMuted
        }
    } catch (_: RuntimeException) {
        ConversationDictationFailure.Unknown
    }

/** The failure [error] stands for: a refusal by its actual cause, and silence by an earlier unresolved failure. */
internal fun ConversationDictationController.resolvedFailure(error: ConversationDictationFailure) =
    when {
        error == ConversationDictationFailure.PermissionDenied -> recognitionPermissionFailure()
        error.isEmptyRecognition -> unresolvedRecognitionFailure ?: error
        else -> error
    }

/**
 * Retries provider disconnects with one logical-session-wide bounded backoff budget. White Noise's own recording
 * goes on without the provider and has a budget of its own.
 */
internal fun ConversationDictationController.recoverProviderDisconnect(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    if (generation.callerAudioEndpointingActive) {
        recoverRecordingOrFail(sessionId, target, ConversationDictationFailure.ProviderDisconnected)
        return
    }
    val disconnectDelays = ConversationDictationController.PROVIDER_DISCONNECT_RETRY_DELAYS_MILLIS
    val delayMillis = restart.nextDisconnectDelay(disconnectDelays)
    if (delayMillis == null) {
        failOrRetainTranscript(sessionId, target, ConversationDictationFailure.ProviderDisconnected)
        return
    }
    scheduleRestart(sessionId, target, delayMillis, "provider_disconnected")
}

/** Opens a fresh provider generation after a fenced, cancellable delay. */
@Suppress("ComplexCondition") // All four predicates fence one immutable scheduled restart.
internal fun ConversationDictationController.scheduleRestart(
    sessionId: Long,
    target: ConversationDictationTarget,
    delayMillis: Long,
    reason: String,
) {
    if (state.sessionId != sessionId || finishRequested) return
    cancelPendingRestart()
    state = ConversationDictationState.Starting(sessionId, target)
    val scheduledRestartId = restart.reserve()
    conversationDictationDiagnostic(
        "event=recognizer_restart_scheduled reason=$reason delay_ms=$delayMillis restart=$scheduledRestartId",
    )
    armSilenceDeadline(sessionId, target)
    restart.install(
        scheduledRestartId,
        scheduleTimeout(delayMillis) {
            if (
                state.sessionId == sessionId &&
                state is ConversationDictationState.Starting &&
                !finishRequested &&
                restart.consume(scheduledRestartId)
            ) {
                resumeRecognitionAfterDelay(sessionId, target)
            }
        },
    )
}

/** Rechecks every revocable native precondition after the delay and before reacquiring capture. */
internal fun ConversationDictationController.resumeRecognitionAfterDelay(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    if (finishRetainedCutShort(sessionId)) return
    if (verifyRestartPreconditions(sessionId, target)) startRecognition(sessionId, target)
}

internal fun ConversationDictationController.cancelPendingRestart() {
    restart.cancel()
}
