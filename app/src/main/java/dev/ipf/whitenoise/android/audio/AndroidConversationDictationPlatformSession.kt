package dev.ipf.whitenoise.android.audio

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import dev.ipf.whitenoise.android.audio.ConversationDictationCallerAudioStream.ProviderTerminal
import java.util.concurrent.atomic.AtomicReference

/**
 * One recognizer generation, which owns [recognizer] from construction to [destroy].
 *
 * @param offline present only for the signer-verified offline provider, whose readiness gates caller audio.
 * @param callerAudio present when White Noise records for this session. The provider's microphone never replaces it:
 *   that one stops after a short silence or a minute, which would cut a long dictation unnoticed.
 */
@Suppress("TooManyFunctions")
internal class AndroidConversationDictationPlatformSession(
    private val recognizer: SpeechRecognizer,
    private val callerAudio: ConversationDictationCallerAudioStream?,
    private val listener: ConversationDictationRecognitionListener,
    private val offline: OfflineSpeechSession?,
    private val providerIsCurrent: () -> Boolean,
) : ConversationDictationRecognitionSession {
    private val recognitionIntent = conversationDictationRecognitionIntent()
    private var started = false
    private var destroyed = false
    private var callerAudioCapturing = false
    private var needsSetup = false
    private val captureFinished = AtomicReference<(() -> Unit)?>(null)

    /** Whether the provider ended this request. Whatever it reports after that changes neither outcome nor cause. */
    private var ended = false

    /** The error that ended the request, kept while its cause is looked up or caller audio closes. */
    private var reportedFailure: OfflineSpeechExplanation? = null
    private var resultAwaitingSettlement: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    /** One exactly-once fence for this recognition generation; createSession owns the next one. */
    private val callerAudioCompletionBarrier =
        ConversationDictationCallerAudioCompletionBarrier(::dispatchOnMain)

    init {
        recognizer.setRecognitionListener(
            @Suppress("TooManyFunctions")
            object : RecognitionListener {
                /** Reports that the platform recognizer is ready for audio. */
                override fun onReadyForSpeech(params: Bundle?) {
                    if (!providerIsCurrent()) {
                        if (!acceptTerminal()) return
                        needsSetup = true
                        deliverAfterCallerAudioCloses(ProviderTerminal.Failure) {
                            listener.onError(ConversationDictationFailure.ProviderUnavailable)
                        }
                    } else {
                        // The live service now owns its descriptor. Our extra reader could
                        // otherwise accept tail writes after the service has stopped reading.
                        if (callerAudio?.continuousStreaming == true) callerAudio.closeProviderEnd()
                        callerAudio?.allowProviderAudio()
                        listener.onReady()
                    }
                }

                /** Reports the first detected speech frame. */
                override fun onBeginningOfSpeech() = listener.onBeginningOfSpeech()

                override fun onRmsChanged(rmsdB: Float) = Unit

                override fun onBufferReceived(buffer: ByteArray?) = Unit

                /** Reports provider end-of-speech while capture closure remains callback-owned. */
                override fun onEndOfSpeech() {
                    if (!callerAudioCapturing) reportCaptureFinished()
                    listener.onEndOfSpeech()
                }

                /** Defers a terminal platform error until caller-owned audio has closed and its cause is known. */
                override fun onError(error: Int) {
                    if (!acceptTerminal()) return
                    val explanation =
                        offline?.explain(error)
                            ?: OfflineSpeechExplanation(error.toConversationDictationFailure()).apply { settle(null) }
                    reportedFailure = explanation
                    needsSetup = error in languageErrors
                    val empty = explanation.fallback.isEmptyRecognition
                    deliverAfterCallerAudioCloses(
                        if (empty) ProviderTerminal.EmptyRecognition else ProviderTerminal.Failure,
                    ) {
                        explanation.whenSettled { reported ->
                            val failure = besideOwnMicrophone(reported)
                            conversationDictationDiagnostic("event=platform_error code=$error failure=${failure.name}")
                            listener.onError(failure)
                        }
                    }
                }

                /** Defers the final transcript until caller-owned audio has closed. */
                override fun onResults(results: Bundle?) {
                    if (!acceptTerminal()) return
                    val transcript = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    val markOnSilentTail =
                        !transcript.isNullOrBlank() &&
                            conversationDictationLetterCount(transcript) == 0f &&
                            callerAudio?.hasUnfinishedSilentTail() == true
                    val text = transcript.takeUnless { markOnSilentTail }
                    resultAwaitingSettlement = text
                    deliverAfterCallerAudioCloses(
                        if (text.isNullOrBlank()) ProviderTerminal.EmptyRecognition else ProviderTerminal.Result,
                    ) {
                        resultAwaitingSettlement = null
                        listener.onResult(text)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    conversationDictationDiagnostic(
                        "event=platform_partial_results has_text=${partialResults.hasRecognitionText()}",
                    )
                }

                override fun onSegmentResults(segmentResults: Bundle) {
                    conversationDictationDiagnostic(
                        "event=platform_segment_results has_text=${segmentResults.hasRecognitionText()}",
                    )
                }

                override fun onEndOfSegmentedSession() {
                    conversationDictationDiagnostic("event=platform_segmented_session_end")
                }

                override fun onLanguageDetection(results: Bundle) {
                    conversationDictationDiagnostic("event=platform_language_detection")
                }

                override fun onEvent(
                    eventType: Int,
                    params: Bundle?,
                ) {
                    conversationDictationDiagnostic("event=platform_event type=$eventType")
                }
            },
        )
    }

    /** Starts listening for one final free-form result without requesting partial hypotheses. */
    override fun start() = start(requireCallerAudio = false)

    override fun startWithCallerAudio() = start(requireCallerAudio = true)

    /** Sends one request to the provider checked again just now, with its own audio stream when it can read one. */
    private fun start(requireCallerAudio: Boolean) {
        check(!started && !destroyed)
        if (!providerIsCurrent()) throw ConversationDictationProviderUnavailableException()
        started = true
        val capturing = callerAudio?.start(waitForProvider = offline != null) == true
        callerAudioCapturing = capturing
        if (!capturing && callerAudio != null) throw ConversationDictationCaptureUnavailableException()
        check(!requireCallerAudio || capturing) { "Caller-audio drain requires a provider audio stream" }
        conversationDictationDiagnostic("event=platform_start_listening caller_audio=$capturing")
        val request = callerAudio?.withCallerAudio(recognitionIntent) ?: recognitionIntent
        val intent = offline?.outgoing(request) ?: request
        // Keep the read end until the provider is ready. SpeechRecognizer.startListening only
        // queues the request on the main looper, so the intent, and the descriptor inside it, is
        // marshalled after this returns; closing here would hand the provider a dead descriptor
        // and fail the session with ERROR_CLIENT.
        runCatching { recognizer.startListening(intent) }
            .onFailure {
                deliverAfterCallerAudioCloses(ProviderTerminal.Failure) {
                    listener.onError(ConversationDictationFailure.Unknown)
                }
            }
    }

    /** Requests the provider to finish the current utterance and return its final result. */
    override fun stop(onAudioCaptureFinished: () -> Unit) {
        conversationDictationDiagnostic("event=platform_stop_listening")
        captureFinished.set(onAudioCaptureFinished)
        // Caller-audio requests finish on descriptor EOF; stopListening would race the final chunk.
        if (callerAudioCapturing) {
            callerAudioCompletionBarrier.requireCaptureClosure()
            callerAudio?.finishCapture(::reportCaptureFinished)
        } else {
            recognizer.stopListening()
        }
    }

    /** Requests a final result when no capture acknowledgement is required. */
    override fun stop() = stop {}

    /** Whether this is the first terminal of the request, which callers take before they publish anything about it. */
    private fun acceptTerminal(): Boolean = !ended.also { ended = true }

    /** Delivers a terminal callback after caller audio closes, queued behind any PipeFailed already posted. */
    private fun deliverAfterCallerAudioCloses(
        terminal: ProviderTerminal,
        delivery: () -> Unit,
    ) {
        if (!callerAudioCapturing) {
            reportCaptureFinished()
            callerAudioCompletionBarrier.deliverImmediately(delivery)
            return
        }
        // Defensive only: callerAudioCapturing can become true only when this immutable stream starts.
        val source = callerAudio ?: return callerAudioCompletionBarrier.deliverImmediately(delivery)
        callerAudioCompletionBarrier.deliver(
            { continuation ->
                source.endFeedAfterProviderTerminal(terminal) { mainHandler.post(continuation) }
            },
            source::onCaptureClosed,
            delivery,
        )
    }

    /** Exposes a result while the caller audio terminal callback is still being delivered. */
    override fun resultAwaitingAudioSettlement(): String? = resultAwaitingSettlement

    /** Retires the ordinary delivery first, so a caller whose time is up hears the failure once and alone. */
    override fun takeReportedFailure(onFailure: (ConversationDictationFailure) -> Unit): Boolean {
        val failure = reportedFailure ?: return false
        callerAudioCompletionBarrier.retire()
        failure.whenSettled { onFailure(besideOwnMicrophone(it)) }
        return true
    }

    /**
     * While White Noise records, a provider's audio error means that it could not read our pipe. A bare server error
     * that broke off the feed names no cause either, so it too counts as a lost connection and the audio is sent again.
     */
    private fun besideOwnMicrophone(failure: ConversationDictationFailure): ConversationDictationFailure {
        val bareServerError = failure == ConversationDictationFailure.ProviderUnavailable && !needsSetup
        val brokeOff = bareServerError && callerAudio?.feedBrokeOff() == true
        return if (callerAudioCapturing && (brokeOff || failure == ConversationDictationFailure.MicrophoneInUse)) {
            ConversationDictationFailure.ProviderDisconnected
        } else {
            failure
        }
    }

    /** Serializes terminal callback decisions with UI actions on Android's main thread. */
    private fun dispatchOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post(action)
    }

    /** Delivers the retained capture acknowledgement once on the main thread. */
    private fun reportCaptureFinished() {
        val callback = captureFinished.getAndSet(null) ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            callback()
        } else {
            mainHandler.post(callback)
        }
    }

    /** Cancels provider work and acknowledges closure of caller-owned capture. */
    override fun cancel(onAudioCaptureFinished: () -> Unit) {
        conversationDictationDiagnostic("event=platform_cancel")
        captureFinished.set(onAudioCaptureFinished)
        callerAudio?.cancel()
        if (!callerAudioCapturing) reportCaptureFinished()
        recognizer.cancel()
    }

    /** Cancels provider work when no capture acknowledgement is required. */
    override fun cancel() = cancel {}

    /** Releases the recognizer and acknowledges closure of caller-owned capture. */
    override fun destroy(onAudioCaptureFinished: () -> Unit) {
        captureFinished.set(onAudioCaptureFinished)
        callerAudio?.cancel()
        if (!callerAudioCapturing) reportCaptureFinished()
        if (destroyed) return
        destroyed = true
        conversationDictationDiagnostic("event=platform_destroy")
        offline?.close()
        recognizer.destroy()
        callerAudio?.closeProviderEnd()
        reportCaptureFinished()
    }

    /** Acknowledges only this recognizer generation’s caller-audio chunk after its final result. */
    override fun acknowledgeCallerAudio(): Boolean = callerAudio?.acknowledge() == true

    /** Lets the recorder decide whether this chunk can still settle under the live-only quiet-audio rules. */
    override fun acknowledgeCallerAudioWhileRecording() = callerAudio?.acknowledge(whileRecording = true) == true

    /** Set by a language error or a changed provider app, and never cleared: each request has its own session. */
    override fun needsSetup(): Boolean = needsSetup

    override fun callerAudioRequest(): ConversationDictationAudioRequest? = callerAudio?.request()

    override fun callerAudioRequestVersion(): String? = callerAudio?.requestVersion()

    override fun acknowledgeCallerAudio(transcript: String): ConversationDictationAudioSettlement? {
        val stream = callerAudio
        return stream?.acknowledge(transcript)
    }

    /** Returns the stable identity of this recognizer generation's exact caller-audio chunk. */
    override fun callerAudioChunkId(): Long? = callerAudio?.chunkId()

    /** Returns capture-side speech evidence for this recognizer generation's exact chunk. */
    override fun callerAudioContainsSpeech(): Boolean? = callerAudio?.containsSpeech()

    /** Distinguishes a successful exact-chunk write from cancellation, stalls and broken pipes. */
    override fun callerAudioFullyFed(): Boolean = callerAudio?.fullyFed() == true

    /** Reports delivery to the reader for a blank provider result. */
    override fun callerAudioConsumedAll(): Boolean = callerAudio?.consumedAllAudio() == true

    /** False without caller audio: a provider with its own microphone gives no such sign before it is ready. */
    override fun callerAudioIsRead(): Boolean = callerAudio?.providerReads() == true

    /** Reports exact final-chunk ownership while the sealed PCM still belongs to this generation. */
    override fun callerAudioIsFinalChunk(): Boolean = callerAudio?.isFinalChunk() == true

    /** Reports pending capture audio that a new feed can claim without recovering held pieces. */
    override fun hasSealedCallerAudio(): Boolean = callerAudio?.hasSealedAudio() == true

    /** Returns this recognizer generation’s unacknowledged caller audio for a replacement request. */
    override fun retryCallerAudio(): Boolean = callerAudio?.retry() == true

    /** Coalesces a provider-rejected short chunk with following PCM before the next generation. */
    override fun retryCallerAudioWithFollowingAudio(): Boolean = callerAudio?.retryWithFollowingAudio() == true

    override fun retryCallerAudioWithContext(): Boolean = callerAudio?.retryWithContext() == true

    /** Gives the fully fed piece back to the capture buffer for later coverage checks. */
    override fun deferCallerAudioPiece(): Boolean = callerAudio?.deferPiece() == true

    /** Releases a covered piece or requeues its original audio. */
    override fun settleDeferredCallerAudioPiece(
        chunkId: Long,
        covered: Boolean,
    ): Boolean = callerAudio?.settleDeferredPiece(chunkId, covered) == true

    /** Splits the current request, when this session feeds the audio itself. */
    override fun retryCallerAudioInPieces(): ConversationDictationPauseEvidence? = callerAudio?.retryInPieces()

    /** Whether White Noise records for this session, known once it has started. */
    override fun usesCallerAudioCapture(): Boolean = callerAudioCapturing

    /** Provider preparation before capture and startup after it do not move the microphone cue deadline. */
    override val recorderStartedAtMillis: Long? get() = callerAudio?.recorderStartedAtMillis

    /** Releases the recognizer when no capture acknowledgement is required. */
    override fun destroy() = destroy {}
}

/** The service cannot use the chosen language, however often it is asked. */
private val languageErrors =
    setOf(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)

/** Reports only whether a callback contained text, never the recognized content. */
private fun Bundle?.hasRecognitionText(): Boolean =
    this
        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
        ?.any { it.isNotBlank() } == true

/**
 * Maps unstable Android speech errors without inventing a cause the error code does not carry.
 *
 * ERROR_SERVER used to join the two network codes, so a recognizer that never touches a network —
 * one whose model is missing, unselected or unloadable — was reported as a service that couldn't
 * connect. SpeechRecognizer has no code for "the provider has no model", and the app cannot tell an
 * on-device provider from a hosted one, so ERROR_SERVER claims only what it proves: the provider
 * could not produce a result. That is the provider's own to fix, and its recovery already opens it.
 * Only ERROR_NETWORK and ERROR_NETWORK_TIMEOUT still assert a network cause.
 */
internal fun Int.toConversationDictationFailure(): ConversationDictationFailure =
    when (this) {
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> ConversationDictationFailure.PermissionDenied
        SpeechRecognizer.ERROR_NO_MATCH -> ConversationDictationFailure.NoMatch
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> ConversationDictationFailure.NoSpeech
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
        -> ConversationDictationFailure.Network
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> ConversationDictationFailure.ProviderDisconnected
        SpeechRecognizer.ERROR_AUDIO -> ConversationDictationFailure.MicrophoneInUse
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS,
        -> ConversationDictationFailure.RecognizerBusy
        SpeechRecognizer.ERROR_SERVER,
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
        -> ConversationDictationFailure.ProviderUnavailable
        else -> ConversationDictationFailure.Unknown
    }
