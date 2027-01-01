package dev.ipf.whitenoise.android.audio

import android.os.Handler
import android.os.Looper
import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.MAX_RETAINED_CALLER_AUDIO_RETRIES
import java.util.concurrent.atomic.AtomicBoolean

/** Emits elapsed, PII-free provider-readiness diagnostics. */
internal fun ConversationDictationController.emitReadiness(phase: ConversationDictationReadinessPhase) {
    val startedAt = readinessStartedAtMillis ?: elapsedRealtime()
    onReadinessEvent(
        ConversationDictationReadinessEvent(
            phase = phase,
            elapsedMillis = (elapsedRealtime() - startedAt).coerceAtLeast(0L),
        ),
    )
}

/** Arms a watchdog that becomes inert as soon as its recognizer generation is replaced. */
internal fun ConversationDictationController.armGenerationTimeout(
    sessionId: Long,
    generationId: Long,
    delayMillis: Long,
    phase: ConversationDictationRecognitionDeadlines.GenerationPhase,
    callback: () -> Unit,
) {
    recognitionDeadlines.armGeneration(sessionId, phase) {
        diagnosticTimeout(
            sessionId,
            delayMillis,
            phase.diagnosticName,
            isCurrent = { state.sessionId == sessionId && generation.activeId == generationId },
            callback = callback,
        )
    }
}

/**
 * Ends an attempt whose time is up. Only a recording that still runs may ask the provider again.
 *
 * A failure the provider already reported stays the reason, and the lookup for its cause may still refine it within
 * its own limit. A provider that has reported nothing timed out, and so did one that found no words before it had
 * all the audio.
 */
internal fun ConversationDictationController.expireRecognition(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    val generationId = generation.activeId
    val session = generation.session
    val reported =
        session?.takeReportedFailure { failure ->
            val reason =
                if (failure.isEmptyRecognition && awaitsMoreAudio(session)) {
                    ConversationDictationFailure.TimedOut
                } else {
                    resolvedFailure(failure)
                }
            if (generationId != null && owns(sessionId, generationId)) {
                recoverExpiredRecognition(sessionId, target, session, reason)
            }
        }
    if (reported != true) {
        recoverExpiredRecognition(sessionId, target, session, ConversationDictationFailure.TimedOut)
    }
}

/** A live second hearing shares its per-piece budget with attempts ended by the watchdog. */
private fun ConversationDictationController.recoverExpiredRecognition(
    sessionId: Long,
    target: ConversationDictationTarget,
    session: ConversationDictationRecognitionSession?,
    failure: ConversationDictationFailure,
) {
    val charged = !finishRequested && recognition.secondHearing.inProgress && canRetryWhileRecording(failure)
    val exhausted =
        charged &&
            recognition.recordFailure(
                session?.callerAudioChunkId(),
                session?.callerAudioRequestVersion(),
                failure.hasProviderCapacityBackoff,
            ) > MAX_RETAINED_CALLER_AUDIO_RETRIES
    if (exhausted) {
        clearRecognitionGeneration(cancel = true)
        failWithRetainedCallerAudio(sessionId, target, failure)
    } else {
        recoverRecordingOrFail(sessionId, target, failure, stopProvider = true)
    }
}

/** Whether White Noise still records, or has not yet handed over all the audio of this request. */
private fun ConversationDictationController.awaitsMoreAudio(session: ConversationDictationRecognitionSession): Boolean =
    session.usesCallerAudioCapture() && (!finishRequested || !session.callerAudioFullyFed())

/** Arms the logical-session safety bound independently of provider generation churn. */
internal fun ConversationDictationController.armSessionTimeout(
    sessionId: Long,
    delayMillis: Long,
    phase: String,
    callback: () -> Unit,
) {
    recognitionDeadlines.armSession {
        diagnosticTimeout(
            sessionId,
            delayMillis,
            phase,
            isCurrent = { state.sessionId == sessionId },
            callback = callback,
        )
    }
}

internal fun ConversationDictationController.diagnosticTimeout(
    sessionId: Long,
    delayMillis: Long,
    phase: String,
    isCurrent: () -> Boolean,
    callback: () -> Unit,
): ConversationDictationTimeoutHandle {
    DictationDiagnostics.record("event=watchdog_armed session=$sessionId phase=$phase timeout_ms=$delayMillis")
    val pending = AtomicBoolean(true)
    val startedAt = elapsedRealtime()
    val handle =
        scheduleTimeout(delayMillis) {
            if (pending.getAndSet(false)) {
                val accepted = isCurrent()
                DictationDiagnostics.record(
                    "event=watchdog_fired session=$sessionId phase=$phase accepted=$accepted " +
                        "elapsed_ms=${elapsedRealtime() - startedAt}",
                )
                if (accepted) callback()
            }
        }
    return ConversationDictationTimeoutHandle {
        if (pending.getAndSet(false)) {
            DictationDiagnostics.record("event=watchdog_cancelled session=$sessionId phase=$phase")
        }
        handle.cancel()
    }
}

/** Posts a cancellable main-thread watchdog used to bound recognizer state transitions. */
internal fun scheduleConversationDictationTimeout(
    delayMillis: Long,
    callback: () -> Unit,
): ConversationDictationTimeoutHandle {
    val handler = Handler(Looper.getMainLooper())
    val runnable = Runnable(callback)
    handler.postDelayed(runnable, delayMillis)
    return ConversationDictationTimeoutHandle { handler.removeCallbacks(runnable) }
}
