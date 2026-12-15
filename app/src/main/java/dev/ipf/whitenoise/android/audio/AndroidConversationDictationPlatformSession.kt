package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

@Suppress("TooManyFunctions")
internal class AndroidConversationDictationPlatformSession(
    context: Context,
    recognitionService: ComponentName,
    private val callerAudio: ConversationDictationCallerAudioStream?,
    private val listener: ConversationDictationRecognitionListener,
    private val waitForProvider: Boolean,
    private val providerIsCurrent: () -> Boolean,
) : ConversationDictationRecognitionSession {
    private val recognizer = SpeechRecognizer.createSpeechRecognizer(context, recognitionService)
    private val recognitionIntent = conversationDictationRecognitionIntent()
    private var started = false
    private var destroyed = false
    private var callerAudioCapturing = false
    private val captureFinished = AtomicReference<(() -> Unit)?>(null)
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
                        deliverAfterCallerAudioCloses {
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

                /** Defers a terminal platform error until caller-owned audio has closed. */
                override fun onError(error: Int) {
                    val mapped = error.toConversationDictationFailure()
                    deliverAfterCallerAudioCloses(emptyRecognition = mapped.isEmptyRecognition) {
                        conversationDictationDiagnostic("event=platform_error code=$error failure=${mapped.name}")
                        listener.onError(mapped)
                    }
                }

                /** Defers the final transcript until caller-owned audio has closed. */
                override fun onResults(results: Bundle?) {
                    val transcript = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    deliverAfterCallerAudioCloses(emptyRecognition = transcript.isNullOrBlank()) {
                        listener.onResult(transcript)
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

    private fun start(requireCallerAudio: Boolean) {
        check(!started && !destroyed)
        if (!providerIsCurrent()) throw ConversationDictationProviderUnavailableException()
        started = true
        val capturing = callerAudio?.start(waitForProvider = waitForProvider) == true
        callerAudioCapturing = capturing
        check(!requireCallerAudio || capturing) { "Caller-audio drain requires a provider audio stream" }
        conversationDictationDiagnostic("event=platform_start_listening caller_audio=$capturing")
        val intent = startIntent(capturing)
        // Keep the read end until the provider is ready. SpeechRecognizer.startListening only
        // queues the request on the main looper, so the intent, and the descriptor inside it, is
        // marshalled after this returns; closing here would hand the provider a dead descriptor
        // and fail the session with ERROR_CLIENT.
        runCatching { recognizer.startListening(intent) }
            .onFailure {
                deliverAfterCallerAudioCloses {
                    listener.onError(ConversationDictationFailure.Unknown)
                }
            }
    }

    /**
     * Adds White Noise's own capture to the request when capture actually started. Capture that
     * refuses to start falls back to the provider's own microphone so a configuration that already
     * works keeps working.
     */
    private fun startIntent(capturing: Boolean): Intent {
        val source = callerAudio
        if (capturing && source != null) {
            return source.withCallerAudio(recognitionIntent)
        }
        if (source != null) {
            conversationDictationDiagnostic("event=caller_audio_unavailable fallback=provider_microphone")
        }
        return recognitionIntent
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

    /** Delivers a terminal callback after caller audio closes, queued behind any PipeFailed already posted. */
    private fun deliverAfterCallerAudioCloses(
        emptyRecognition: Boolean = false,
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
                source.endFeedAfterProviderTerminal(emptyRecognition) { mainHandler.post(continuation) }
            },
            source::onCaptureClosed,
            delivery,
        )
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
        recognizer.destroy()
        callerAudio?.closeProviderEnd()
        reportCaptureFinished()
    }

    /** Acknowledges only this recognizer generation’s caller-audio chunk after its final result. */
    override fun acknowledgeCallerAudio(): Boolean = callerAudio?.acknowledge() == true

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

    /** Reports exact final-chunk ownership while the sealed PCM still belongs to this generation. */
    override fun callerAudioIsFinalChunk(): Boolean = callerAudio?.isFinalChunk() == true

    /** Returns this recognizer generation’s unacknowledged caller audio for a replacement request. */
    override fun retryCallerAudio(): Boolean = callerAudio?.retry() == true

    /** Coalesces a provider-rejected short chunk with following PCM before the next generation. */
    override fun retryCallerAudioWithFollowingAudio(): Boolean = callerAudio?.retryWithFollowingAudio() == true

    override fun retryCallerAudioWithContext(): Boolean = callerAudio?.retryWithContext() == true

    /** Reports the actual capture mode after start; a failed caller-audio start falls back safely. */
    override fun usesCallerAudioCapture(): Boolean = callerAudioCapturing

    /** Releases the recognizer when no capture acknowledgement is required. */
    override fun destroy() = destroy {}
}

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

internal const val OFFLINE_SPEECH_TO_TEXT_PACKAGE = "app.offlinespeechtotext"

// Verified against production APKs. A new distribution signing key requires separate verification.
internal const val OFFLINE_SPEECH_TO_TEXT_SIGNER = "3f23b7b5920072e9f1dd4e49c9c051e5c2c374504a644f693be4093ab86638ff"
internal val offlineSpeechRecognitionService: ComponentName by lazy {
    ComponentName(OFFLINE_SPEECH_TO_TEXT_PACKAGE, "dev.notune.transcribe.VoiceRecognitionService")
}

/** Installation metadata used to notice provider changes across an asynchronous speech hand-off. */
internal data class SpeechProviderInstallation(
    val signer: String?,
    val firstInstallTime: Long,
    val lastUpdateTime: Long,
    val versionCode: Long,
)

@Suppress("DEPRECATION")
internal fun PackageManager.speechProviderInstallation(packageName: String): SpeechProviderInstallation? =
    runCatching {
        val installed = getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val currentSigner = installed.signingInfo?.apkContentsSigners?.singleOrNull()
        val signer =
            currentSigner?.let { signature ->
                MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") {
                    "%02x".format(it)
                }
            }
        SpeechProviderInstallation(
            signer,
            installed.firstInstallTime,
            installed.lastUpdateTime,
            installed.longVersionCode,
        )
    }.getOrNull()

/** Recovery guidance shown when no usable speech recognition provider is ready for dictation. */
internal enum class DictationProviderRecoveryGuidance {
    MissingOfflineProvider,
    VerifiedOfflineSetupNeeded,
    GenericUnavailable,
}

/**
 * Picks dictation recovery guidance from the user's [chosenPackage] and [offlineInstallation],
 * recommending setup only for the signer-verified offline provider.
 */
internal fun dictationProviderRecoveryGuidance(
    chosenPackage: String?,
    offlineInstallation: SpeechProviderInstallation?,
): DictationProviderRecoveryGuidance =
    when {
        chosenPackage != null && chosenPackage != OFFLINE_SPEECH_TO_TEXT_PACKAGE ->
            DictationProviderRecoveryGuidance.GenericUnavailable
        offlineInstallation == null -> DictationProviderRecoveryGuidance.MissingOfflineProvider
        offlineInstallation.isVerifiedOfflineSpeech() -> DictationProviderRecoveryGuidance.VerifiedOfflineSetupNeeded
        else -> DictationProviderRecoveryGuidance.GenericUnavailable
    }

internal fun SpeechProviderInstallation.isVerifiedOfflineSpeech(): Boolean = signer == OFFLINE_SPEECH_TO_TEXT_SIGNER

internal fun PackageManager.verifiedOfflineSpeechProvider(): SpeechProviderInstallation? =
    speechProviderInstallation(OFFLINE_SPEECH_TO_TEXT_PACKAGE)?.takeIf { it.isVerifiedOfflineSpeech() }

internal fun PackageManager.hasVerifiedOfflineSpeechProvider(): Boolean = verifiedOfflineSpeechProvider() != null

/** Verified, enabled Offline Speech to Text new enough to transcribe received audio files on this Android. */
internal fun offlineSpeechReadyForAttachments(context: Context): Boolean {
    val providers =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { discoverConversationDictationProviders(context) }.getOrNull()
        } else {
            null
        }
    val choice =
        providers
            ?.singleOrNull { it.packageName == OFFLINE_SPEECH_TO_TEXT_PACKAGE }
            ?.choices
            ?.singleOrNull { it.service == offlineSpeechRecognitionService && it.verifiedOffline }
    return choice != null && choice.versionCode >= MIN_FILE_AUDIO_VERSION
}
