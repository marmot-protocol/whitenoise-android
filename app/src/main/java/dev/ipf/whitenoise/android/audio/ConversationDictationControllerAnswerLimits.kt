package dev.ipf.whitenoise.android.audio

import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.CALLER_AUDIO_DRAIN_TIMEOUT_MILLIS
import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.STARTING_TIMEOUT_MILLIS

/** A provider may load its speech model before it reports readiness. Own capture loses nothing meanwhile. */
internal const val CALLER_AUDIO_START_TIMEOUT_MILLIS = 30_000L

private const val LONGEST_REQUEST_MILLIS = CONTINUOUS_CALLER_AUDIO_SEGMENT_SECONDS * 1_000L

/** The slowest supported recognizer needs five seconds for one second of audio. */
private const val SLOWEST_DECODE_FACTOR = 5L

/** How long one request over [pendingMillis] of audio may take; a longer queue is sent as several requests. */
internal fun callerAudioAnswerLimitMillis(pendingMillis: Long): Long =
    maxOf(
        CALLER_AUDIO_DRAIN_TIMEOUT_MILLIS,
        CALLER_AUDIO_START_TIMEOUT_MILLIS + SLOWEST_DECODE_FACTOR * minOf(pendingMillis, LONGEST_REQUEST_MILLIS),
    )

/** The answer limit for the audio waiting now. */
internal fun ConversationDictationController.currentAnswerLimitMillis(): Long =
    callerAudioAnswerLimitMillis(runCatching(platform::callerAudioPendingMillis).getOrDefault(0L))

/** Bounds a provider that never becomes ready, by a longer limit once White Noise's own capture runs. */
internal fun ConversationDictationController.armStartupTimeout(
    sessionId: Long,
    target: ConversationDictationTarget,
    generationId: Long,
    startedAtElapsedMillis: Long,
) {
    val delayMillis =
        if (generation.callerAudioEndpointingActive) CALLER_AUDIO_START_TIMEOUT_MILLIS else STARTING_TIMEOUT_MILLIS
    armGenerationTimeout(
        sessionId,
        generationId,
        delayMillis,
        ConversationDictationRecognitionDeadlines.GenerationPhase.Startup,
    ) {
        conversationDictationDiagnostic(
            "event=recognizer_start_timeout generation=$generationId " +
                "elapsed_ms=${elapsedRealtime() - startedAtElapsedMillis}",
        )
        // The drain limit already covers a finished recording, so the live limit is not armed for it.
        if (providerHears) {
            armLiveAnswerTimeout(sessionId, target, generationId)
        } else {
            expireRecognition(sessionId, target)
        }
    }
}

/**
 * A provider may report readiness late or never while it already works on the audio it was given. The verified offline
 * provider gets its audio only once it is ready, which it reports before it loads its model, so it never needs this.
 */
private val ConversationDictationController.providerHears: Boolean
    get() {
        val bounded = !finishRequested || state.sessionId?.let(recognitionDeadlines::isDraining) == true
        val working = generation.hasSpeech || generation.session?.callerAudioIsRead() == true
        return generation.callerAudioEndpointingActive && bounded && working
    }

/** The first request of a recording learns only by starting that White Noise's own capture runs. */
internal fun ConversationDictationController.noteCallerAudioStarted(
    sessionId: Long,
    target: ConversationDictationTarget,
    generationId: Long,
    startedAtElapsedMillis: Long,
) {
    val firstRequest = !generation.callerAudioEndpointingActive
    // The watchdog includes setup. The cue starts only when AudioRecord reports recording.
    generation.markCallerAudioEndpointing(generation.session?.recorderStartedAtMillis ?: startedAtElapsedMillis)
    if (firstRequest && state is ConversationDictationState.Starting) {
        armStartupTimeout(sessionId, target, generationId, startedAtElapsedMillis)
    }
    armSilenceDeadline(sessionId, target)
}

/**
 * Bounds a ready provider that never answers while recording goes on: it hears at most one live request, then needs
 * its time to decode it. After Paste or Send the drain limit covers this instead. The limit runs from the first of
 * hearing and readiness, because a late readiness brings no text.
 */
internal fun ConversationDictationController.armLiveAnswerTimeout(
    sessionId: Long,
    target: ConversationDictationTarget,
    generationId: Long,
) {
    if (finishRequested || !generation.callerAudioEndpointingActive || recognitionDeadlines.awaitsAnswer) return
    armGenerationTimeout(
        sessionId,
        generationId,
        LONGEST_REQUEST_MILLIS + callerAudioAnswerLimitMillis(LONGEST_REQUEST_MILLIS),
        ConversationDictationRecognitionDeadlines.GenerationPhase.Processing,
    ) {
        expireRecognition(sessionId, target)
    }
}

/** Resolved audio is progress, so the rest of the queue gets a fresh limit. A failed attempt does not. */
internal fun ConversationDictationController.renewCallerAudioDrainTimeout(
    sessionId: Long,
    target: ConversationDictationTarget,
) {
    if (recognitionDeadlines.isDraining(sessionId)) {
        recognitionDeadlines.clearSession()
        armCallerAudioDrainTimeout(sessionId, target)
    }
}
