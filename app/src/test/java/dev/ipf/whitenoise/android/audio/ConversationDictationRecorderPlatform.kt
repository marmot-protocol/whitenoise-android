package dev.ipf.whitenoise.android.audio

import java.util.concurrent.LinkedBlockingQueue

/** Gives a controller the real [owner] of the recordings. Every request to the speech service goes to [onRequest]. */
internal class DictationRecorderPlatform(
    private val owner: ConversationDictationCaptureOwner,
    private val onRequest: (DictationStreamSession) -> Unit,
) : ConversationDictationPlatform {
    /** How long the microphone has heard nothing but silence, or null before any speech. */
    var silenceMillis: Long? = null

    /** Whether Android lets the app use the microphone now. */
    var access = ConversationDictationMicrophoneAccess.Granted

    /** Whether the phone still has its speech service. */
    var recognitionInstalled = true

    override fun hasRecordAudioPermission() = true

    override fun microphoneAccess() = access

    override fun recognitionAvailable() = recognitionInstalled

    /** Makes White Noise record by itself, so the recorder can end before the service is done. */
    override fun callerAudioRequirement() = ConversationDictationCallerAudioRequirement.Supported

    override fun callerAudioSilenceMillis() = silenceMillis

    override fun followUpCaptureSupported() = true

    /** Hands the real recorders to the queue. */
    override fun followUpCaptures() = owner

    override fun callerAudioHasPending() = owner.hasPending()

    /** Asks the real recorder, which knows whether it ended by itself. */
    override fun acknowledgeRetainedCallerAudioFailure() = owner.acknowledgeRetainedFailure()

    /** Ends the recording but keeps its audio. */
    override fun finishCallerAudioCapture(onClosed: () -> Unit) = owner.finish(onClosed)

    override fun whenCallerAudioSealed(onSealed: () -> Unit) = owner.whenSealed(onSealed)

    /** Ends the recording and drops its audio. */
    override fun discardCallerAudio(onClosed: () -> Unit) = owner.discard(onClosed)

    /** Attaches a request to the recording, which is when the recorder tells its kept failure. */
    override fun createSession(listener: ConversationDictationRecognitionListener): DictationStreamSession {
        val capture = checkNotNull(owner.acquire())
        val failure = mainThreadDictationCallerAudioFailure(listener, capture::acknowledgeFailure)
        val stream = checkNotNull(capture.openProviderStream(failure, contextEdges = null))
        return DictationStreamSession(stream, listener).also(onRequest)
    }
}

/** One request to a service that listens at once and answers when the test says so. */
internal class DictationStreamSession(
    val stream: ConversationDictationCallerAudioStream,
    val listener: ConversationDictationRecognitionListener,
) : ConversationDictationRecognitionSession {
    override fun start() {
        check(stream.start()) { "no audio to recognize" }
        listener.onReady()
    }

    override fun stop() = stop {}

    /** Paste ends only the recording. The service still has to answer. */
    override fun stop(onAudioCaptureFinished: () -> Unit) = stream.finishCapture(onAudioCaptureFinished)

    override fun cancel() = stream.cancel()

    /** Returns unanswered audio to the buffer. */
    override fun destroy() = stream.cancel()

    override fun callerAudioRequest() = stream.request()

    override fun callerAudioRequestVersion() = stream.requestVersion()

    override fun acknowledgeCallerAudio(transcript: String) = stream.acknowledge(transcript)

    override fun callerAudioChunkId() = stream.chunkId()

    override fun callerAudioContainsSpeech() = stream.containsSpeech()

    override fun callerAudioFullyFed() = stream.fullyFed()

    override fun callerAudioIsFinalChunk() = stream.isFinalChunk()

    override fun retryCallerAudio() = stream.retry()

    override fun usesCallerAudioCapture() = true
}

/** Hears one phrase for every [say], and waits for it as a microphone does. */
internal class DictationPhraseRecorder : ConversationDictationAudioCaptureDevice {
    private val phrases = LinkedBlockingQueue<Unit>()
    private var said = 0

    @Volatile
    private var waits = 0
    override val initialized = true
    override val recording = true

    /** Says one phrase. */
    fun say() {
        said += 1
        phrases.put(Unit)
    }

    /** Waits until every phrase is heard and the recorder listens for the next one. */
    fun awaitHeard() = awaitCondition { waits > said }

    override fun start() = Unit

    override fun read(
        target: ShortArray,
        waitForSamples: Boolean,
    ): Int {
        if (waitForSamples) {
            waits += 1
            phrases.take()
        } else {
            phrases.poll() ?: return 0
        }
        target.fill(LOUD, 0, PHRASE.size / 2)
        return PHRASE.size / 2
    }

    override fun stop() = Unit

    override fun release() = Unit

    companion object {
        private const val LOUD: Short = 0x4000

        /** The PCM of one phrase. */
        val PHRASE = byteArrayOf(0, 0x40, 0, 0x40)
    }
}
