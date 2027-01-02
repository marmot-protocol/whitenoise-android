@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.ParcelFileDescriptor
import android.speech.RecognizerIntent

internal interface ConversationDictationRecognitionListener {
    /** Reports that the provider is ready to receive speech. */
    fun onReady()

    /** Signals real speech so an armed post-segment silence timer cannot finish mid-utterance. */
    fun onBeginningOfSpeech() = Unit

    /** Reports that the provider stopped detecting speech and is preparing a final result. */
    fun onEndOfSpeech()

    /** Delivers one provider-final transcript segment, or null when no segment was produced. */
    fun onResult(transcript: String?)

    /** Delivers a normalized recognition failure for the active generation. */
    fun onError(error: ConversationDictationFailure)

    /** Only the current generation can consume a capture failure waiting on the main queue. */
    fun onCallerAudioFailure(
        failure: ConversationDictationCallerAudioFailure,
        acknowledge: () -> Boolean,
    ) {
        if (acknowledge()) onError(failure.recognitionFailure)
    }
}

internal interface ConversationDictationRecognitionSession {
    /** Begins recognition for this provider generation. */
    fun start()

    fun startWithCallerAudio() = start()

    /** Requests a final result while preserving provider output already in flight. */
    fun stop()

    /** Requests a final result and reports when microphone capture has actually ended. */
    fun stop(onAudioCaptureFinished: () -> Unit) {
        stop()
        onAudioCaptureFinished()
    }

    /** Abandons recognition without requesting a final result. */
    fun cancel()

    /** Abandons recognition and reports when microphone capture has actually ended. */
    fun cancel(onAudioCaptureFinished: () -> Unit) {
        cancel()
        onAudioCaptureFinished()
    }

    /** Releases the provider resources owned by this generation. */
    fun destroy()

    /** Releases this generation and reports when microphone capture has actually ended. */
    fun destroy(onAudioCaptureFinished: () -> Unit) {
        destroy()
        onAudioCaptureFinished()
    }

    /**
     * Hands a failure the provider already reported, but which this generation has not delivered yet, to [onFailure].
     *
     * It replaces the ordinary delivery. [onFailure] runs once on the main thread, now or when the lookup for the
     * cause ends, and not at all after [destroy]. Returns false when the provider has reported no failure.
     */
    fun takeReportedFailure(onFailure: (ConversationDictationFailure) -> Unit): Boolean = false

    /** The provider's text while caller-audio settlement can still report a preceding pipe failure. */
    fun resultAwaitingAudioSettlement(): String? = null

    /** Whether the reported failure names a missing language or service, which another request cannot change. */
    fun needsSetup(): Boolean = false

    /** Releases the exact caller-audio chunk only after this generation's final was accepted. */
    fun acknowledgeCallerAudio(): Boolean = false

    /** Releases the caller-audio chunk if capture has not begun sealing. */
    fun acknowledgeCallerAudioWhileRecording(): Boolean = false

    /** Production caller-audio requests carry exact replay and newly covered PCM provenance. */
    fun callerAudioRequest(): ConversationDictationAudioRequest? = null

    /** Retry identity survives a feeder failure that already requeued its PCM. */
    fun callerAudioRequestVersion(): String? = callerAudioRequest()?.version

    /** Accepts only a fully fed request, atomically settling audio and its transcript edit. */
    fun acknowledgeCallerAudio(transcript: String): ConversationDictationAudioSettlement? = null

    /** Stable identity for the exact caller-audio chunk claimed by this generation. */
    fun callerAudioChunkId(): Long? = null

    /** Reports capture-side speech evidence for the exact caller-audio chunk, when available. */
    fun callerAudioContainsSpeech(): Boolean? = null

    /** Pipe closure alone is not proof that the provider received the entire owned chunk. */
    fun callerAudioFullyFed(): Boolean = false

    /** Whether the provider consumed all written bytes before returning an empty answer. */
    fun callerAudioConsumedAll(): Boolean = callerAudioFullyFed()

    /** Whether the provider reads its audio, which it may do before it reports readiness. */
    fun callerAudioIsRead(): Boolean = false

    /** True only when this generation owns the sealed capture's last remaining chunk. */
    fun callerAudioIsFinalChunk(): Boolean = false

    /** Whether a sealed request can still be resolved before recovering a held piece. */
    fun hasSealedCallerAudio(): Boolean = false

    /** Requeues the exact caller-audio chunk when this generation failed before a usable final. */
    fun retryCallerAudio(): Boolean = false

    /** Requeues a no-speech chunk with following audio so it cannot block later captured speech. */
    fun retryCallerAudioWithFollowingAudio(): Boolean = retryCallerAudio()

    fun retryCallerAudioWithContext(): Boolean = false

    /** Elapsed time when the native recorder first reported recording, independent of provider setup or retries. */
    val recorderStartedAtMillis: Long? get() = null

    /** Holds a fully fed piece whose transcript coverage depends on the later results. */
    fun deferCallerAudioPiece(): Boolean = false

    /** Discards a covered piece or puts its exact PCM back at the head of the queue. */
    fun settleDeferredCallerAudioPiece(
        chunkId: Long,
        covered: Boolean,
    ): Boolean = false

    /** Requeues the exact caller-audio chunk as smaller requests and returns the evidence for its cuts. */
    fun retryCallerAudioInPieces(): ConversationDictationPauseEvidence? = null

    /** Whether this generation successfully started White Noise-owned microphone capture. */
    fun usesCallerAudioCapture(): Boolean = false
}

internal class ConversationDictationProviderUnavailableException : IllegalStateException()

/** Effective microphone access after combining the runtime grant with Android's app-op policy. */
internal enum class ConversationDictationMicrophoneAccess {
    Granted,
    RuntimePermissionRequired,
    AppOpDenied,
    MicrophoneMuted,
}

internal interface ConversationDictationPlatform {
    /** Separates recorder ownership from a discarded capture belonging to an older gesture. */
    fun beginCaptureSession() = Unit

    /** Resolves and pins a new gesture; false asks for a provider before microphone access. */
    fun prepareProviderSelection(): Boolean = true

    /**
     * Resolves and pins a new gesture, calling [onPrepared] on Main with whether a provider was
     * resolved. Synchronous test platforms inherit this default; Android offloads discovery off Main.
     */
    fun prepareProviderSelectionAsync(onPrepared: (Boolean) -> Unit): ConversationDictationTimeoutHandle {
        onPrepared(runCatching(::prepareProviderSelection).getOrDefault(false))
        return ConversationDictationTimeoutHandle {}
    }

    /** Checks the already pinned identity without resolving preferences again. */
    fun pinnedRecognitionConfigured(): Boolean = recognitionConfigured()

    fun providerActivityIntent(): Intent = conversationDictationRecognitionActivityIntent()

    fun pinnedProviderStillAvailable(): Boolean = true

    /** Whether White Noise currently has permission to capture microphone audio. */
    fun hasRecordAudioPermission(): Boolean

    /** Distinguishes a requestable runtime denial from a settings-owned app-op denial. */
    fun microphoneAccess(): ConversationDictationMicrophoneAccess =
        if (hasRecordAudioPermission()) {
            ConversationDictationMicrophoneAccess.Granted
        } else {
            ConversationDictationMicrophoneAccess.RuntimePermissionRequired
        }

    /** Registers before noting this explicit capture attempt; null means native recovery is unavailable. */
    fun requestMicrophoneUnblock(onChanged: () -> Unit): (() -> Unit)? = null

    /** Whether Android has an explicit selected recognition service to validate after permission. */
    fun recognitionConfigured(): Boolean = recognitionAvailable()

    /**
     * The package of the speech service this session resolved, or null when none is installed.
     * A failure the user can only clear inside that app needs somewhere to send them.
     */
    fun speechProviderPackage(): String? = null

    /** The SHA-256 signing certificate digest of the resolved speech provider, or null if unavailable. */
    fun speechProviderSignerSha256(): String? = null

    /** Whether the pinned speech provider is a verified offline distribution. */
    fun isVerifiedOfflineSpeechProvider(): Boolean = false

    /** Whether an in-process recognition service can be created. */
    fun recognitionAvailable(): Boolean

    /** Whether Android can resolve the provider-owned recognition Activity. */
    fun recognitionActivityAvailable(): Boolean = true

    /** Checks provider-Activity readiness and returns a handle that invalidates late callbacks. */
    fun checkRecognitionActivity(callback: (Boolean) -> Unit): ConversationDictationTimeoutHandle {
        callback(recognitionActivityAvailable())
        return ConversationDictationTimeoutHandle {}
    }

    /**
     * What is already known about the resolved provider's ability to transcribe audio White Noise
     * captures itself.
     *
     * The default keeps every platform that opens the microphone for the app on the in-app path.
     */
    @Suppress("MaxLineLength")
    fun callerAudioRequirement(): ConversationDictationCallerAudioRequirement = ConversationDictationCallerAudioRequirement.NotNeeded

    /**
     * Establishes an unknown caller-audio answer without opening the microphone, then reports it
     * exactly once. The returned handle prevents both a late callback and a recorded verdict.
     */
    @Suppress("MaxLineLength")
    fun probeCallerAudioSupport(callback: (ConversationDictationCallerAudioRequirement) -> Unit): ConversationDictationTimeoutHandle {
        callback(callerAudioRequirement())
        return ConversationDictationTimeoutHandle {}
    }

    /** Whether capture still owns sealed, partial, or in-flight caller audio for the logical session. */
    fun callerAudioHasPending(): Boolean = false

    /** Detaches a closed recording while retaining its unresolved PCM for its original chat. */
    fun parkCallerAudio(): ConversationDictationParkedAudio? = null

    /**
     * Accepts an existing capture failure without hiding later faults or proving closure.
     */
    fun acknowledgeRetainedCallerAudioFailure(): ConversationDictationCallerAudioFailure? = null

    /** Capture-side quiet time, or null when the provider owns microphone capture. */
    fun callerAudioSilenceMillis(): Long? = null

    /** Length of the unacknowledged caller audio, which tells how long a slow provider may need for it. */
    fun callerAudioPendingMillis(): Long = 0L

    /** Whether White Noise's own recorder ended before anyone asked it to stop. */
    fun callerAudioCaptureEnded(): Boolean = false

    /** Seals the current caller-audio tail when no provider generation currently owns it. */
    fun finishCallerAudioCapture(onClosed: () -> Unit): Boolean = false

    /** Observes the sealed caller-audio tail and its terminal report, independently of native release. */
    fun whenCallerAudioSealed(onSealed: () -> Unit): Boolean = finishCallerAudioCapture(onSealed)

    /** Interrupts a stalled recorder without discarding its already captured PCM. */
    fun forceCallerAudioCaptureClosure(onClosed: () -> Unit): Boolean = false

    /** Releases volatile caller audio at logical-session teardown. */
    fun discardCallerAudio(onClosed: () -> Unit): Boolean = false

    /** Whether the current session records through White Noise, so a second recording can be held back. */
    fun followUpCaptureSupported(): Boolean = false

    /** Recorders that only buffer audio beside the session capture; null when unsupported. */
    fun followUpCaptures(): ConversationDictationFollowUpCaptures? = null

    /**
     * Asks the pinned provider whether its speech model can serve a request, before any audio is captured.
     *
     * [onAnswer] runs once on Main. A platform that cannot ask reports [OfflineSpeechModelReadiness.Unknown]
     * inline, which starts the session as if the question did not exist.
     */
    fun checkSpeechModel(onAnswer: (OfflineSpeechModelReadiness) -> Unit): ConversationDictationTimeoutHandle {
        onAnswer(OfflineSpeechModelReadiness.Unknown)
        return ConversationDictationTimeoutHandle {}
    }

    /**
     * Plays the short sound that says dictation is listening, and returns the way to stop it.
     *
     * It returns at once, and audio the app captures while the sound lasts is handed on as silence. Null means
     * nothing was played: the ringer mode silences it, a screen reader is speaking, another cue still sounds, or
     * it could not start within its deadline, which counts from [listeningAtElapsedMillis], when listening began.
     */
    fun playListeningCue(listeningAtElapsedMillis: Long): (() -> Unit)? = null

    /** Creates one recognition generation whose callbacks are owned by [listener]. */
    fun createSession(listener: ConversationDictationRecognitionListener): ConversationDictationRecognitionSession

    /** Creates one generation for [target], whose cached names may help the provider spell what it hears. */
    fun createSession(
        target: ConversationDictationTarget,
        listener: ConversationDictationRecognitionListener,
    ): ConversationDictationRecognitionSession = createSession(listener)
}

internal fun interface ConversationDictationTimeoutHandle {
    /** Prevents this timeout or readiness callback from mutating controller state. */
    fun cancel()
}

internal const val VOICE_RECOGNITION_SERVICE_SETTING = "voice_recognition_service"

/** Builds the privacy-preferring intent shared by app-owned and provider-Activity recognition. */
internal fun conversationDictationRecognitionIntent(): Intent =
    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)

/** Builds the provider-Activity intent used by the compatibility fallback surface. */
internal fun conversationDictationRecognitionActivityIntent(component: ComponentName? = null): Intent =
    conversationDictationRecognitionIntent().apply {
        component?.let {
            setPackage(it.packageName)
            setComponent(it)
        }
    }

/** Reports whether this Android version defines the caller-supplied audio recognizer extras. */
internal fun conversationDictationAudioSourceSupported(): Boolean {
    val sdk = Build.VERSION.SDK_INT
    return sdk >= Build.VERSION_CODES.TIRAMISU
}

/**
 * Declares audio White Noise captured itself, so a provider that cannot open the microphone for an
 * app-owned session can still transcribe.
 *
 * Returns a copy. The caller keeps a plain recognition intent to compare against and to reuse, and
 * the descriptor never ends up attached to an intent that outlives the capture it belongs to.
 *
 * The session stays unsegmented on purpose. `EXTRA_SEGMENTED_SESSION` would move results onto
 * [android.speech.RecognitionListener.onSegmentResults], while the controller reads the transcript
 * from `onResults`, so asking for it would deliver audio the app then ignored.
 */
internal fun Intent.withConversationDictationAudioSource(source: ParcelFileDescriptor): Intent =
    Intent(this).apply {
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, source)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, CALLER_AUDIO_CHANNEL_COUNT)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, CALLER_AUDIO_SAMPLE_RATE_HZ)
    }

/**
 * Opens a caller-audio source that is already at end of audio, for asking a provider whether it
 * reads the descriptor at all without opening the microphone.
 *
 * A provider that reads it sees an empty utterance and answers with no match or an empty result. One
 * that ignores it tries the microphone it is not allowed to open and the framework refuses the
 * session, which is the distinction worth probing for.
 */
internal fun conversationDictationEmptyCallerAudioSource(): ParcelFileDescriptor? =
    runCatching {
        val pipe = ParcelFileDescriptor.createPipe()
        // Closing the write end now is what makes the source report end of audio immediately.
        runCatching { pipe[1].close() }
        pipe[0]
    }.getOrNull()
