package dev.ipf.whitenoise.android.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.system.Os
import java.io.FileDescriptor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.max

/** The PCM layout White Noise captures in and declares to the provider. */
internal const val CALLER_AUDIO_SAMPLE_RATE_HZ = 16_000
internal const val CALLER_AUDIO_CHANNEL_COUNT = 1
private const val MILLIS_PER_SECOND = 1_000L

/** Keep one second of following audio before exposing the newest sentence boundary. */
internal const val CALLER_AUDIO_MINIMUM_TAIL_BYTES = CALLER_AUDIO_SAMPLE_RATE_HZ * 2

/** One read per 100 ms of mono 16 kHz audio. */
private const val FRAMES_PER_READ = 1_600
private const val BYTES_PER_FRAME = 2
internal const val CALLER_AUDIO_SPEECH_PEAK = 0.02f
internal const val CALLER_AUDIO_SHORT_FULL_SCALE = 32_768f
private const val MIN_SPEECH_EVIDENCE_PEAK = 1f / CALLER_AUDIO_SHORT_FULL_SCALE
private const val BUFFER_READS = 4

/** Bounds the in-progress read plus immediately available native-buffer reads after completion. */
private const val POST_ACTION_CAPTURE_DRAIN_READS = 6

/** Bounds the tail drain even when recorder reads take longer than their nominal 100 ms. */
private const val POST_ACTION_CAPTURE_DRAIN_MILLIS = 750L
private const val FORCED_CAPTURE_SEAL_GRACE_MILLIS = 750L

/** A caller-audio failure that must be surfaced to the owning recognition session. */
internal enum class ConversationDictationCallerAudioFailure {
    BufferFull,
    CaptureFailed,
    PipeFailed,

    /** The service is still there but has stopped reading its audio. */
    PipeStalled,

    /** Android gave the microphone to another app, so the recorder returns silence instead of speech. */
    Silenced,
    ;

    /** Whether one request lost its pipe while the recording itself is unharmed. */
    val pipeOnly: Boolean get() = this == PipeFailed || this == PipeStalled

    /** Whether no more audio can come, unlike after a full buffer that a running request empties. */
    val endsRecording: Boolean get() = this == CaptureFailed || this == Silenced
}

/** Narrow capture-device boundary that keeps lifecycle behavior directly testable off-device. */
internal interface ConversationDictationAudioCaptureDevice {
    val initialized: Boolean
    val recording: Boolean

    /** Whether Android currently replaces this recorder's audio with silence. */
    val silenced: Boolean get() = false

    /** Begins microphone acquisition; the capture owner prevents duplicate starts. */
    fun start()

    /** Reads PCM16, optionally waiting for samples; completion drains only immediately available audio. */
    fun read(
        target: ShortArray,
        waitForSamples: Boolean = true,
    ): Int

    /** Stops acquiring microphone samples without acknowledging any buffered audio. */
    fun stop()

    /** Releases native recorder resources after capture stops or initialization fails. */
    fun release()
}

/** Injectable pipe boundary used to exercise provider disconnects without mocked session state. */
internal fun interface ConversationDictationAudioPipeWriter {
    /** Writes at most [length] bytes from [offset], returning progress or throwing a pipe I/O failure. */
    fun write(
        descriptor: FileDescriptor,
        source: ByteArray,
        offset: Int,
        length: Int,
    ): Int
}

/** What a production capture reads from: Android's recorder, with the start cue's stretch handed on as silence. */
internal fun productionCaptureDevice(recorder: AudioRecord): ConversationDictationAudioCaptureDevice =
    AndroidConversationDictationAudioCaptureDevice(recorder).silentDuringStartCue()

/** Production adapter around Android's microphone recorder. */
private class AndroidConversationDictationAudioCaptureDevice(
    private val recorder: AudioRecord,
) : ConversationDictationAudioCaptureDevice {
    override val initialized: Boolean get() = recorder.state == AudioRecord.STATE_INITIALIZED
    override val recording: Boolean get() = recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING
    override val silenced: Boolean
        get() = runCatching { recorder.activeRecordingConfiguration?.isClientSilenced }.getOrNull() == true

    /** Begins native microphone recording after the owner has checked device initialization. */
    override fun start() = recorder.startRecording()

    /** Reads PCM16, optionally waiting for samples; completion drains only immediately available audio. */
    override fun read(
        target: ShortArray,
        waitForSamples: Boolean,
    ): Int =
        recorder.read(
            target,
            0,
            target.size,
            if (waitForSamples) AudioRecord.READ_BLOCKING else AudioRecord.READ_NON_BLOCKING,
        )

    /** Stops acquiring microphone samples without acknowledging any buffered audio. */
    override fun stop() = recorder.stop()

    /** Releases native recorder resources after capture stops or initialization fails. */
    override fun release() = recorder.release()
}

/**
 * Owns one continuous microphone capture for a logical dictation session.
 *
 * Recognition generations attach one provider stream at a time. Capture is split into immutable
 * sentence-aware fresh chunks bounded at 15 seconds. It remains active while the provider returns a
 * final and the next recognizer is created. Contextual requests may replay up to 30 seconds.
 * Queued, in-flight and recognized-context PCM is bounded to [MAX_DICTATION_BUFFER_SECONDS];
 * overflow stops capture instead of silently dropping a read.
 */
@Suppress("TooManyFunctions")
internal class ConversationDictationCallerAudio internal constructor(
    private val device: ConversationDictationAudioCaptureDevice,
    private val buffer: ConversationDictationAudioChunkBuffer,
    private val pipeWriter: ConversationDictationAudioPipeWriter =
        ConversationDictationAudioPipeWriter { descriptor, source, offset, length ->
            Os.write(descriptor, source, offset, length)
        },
    private val minSentenceChunkBytes: Int = MIN_SENTENCE_CHUNK_BYTES,
    internal val continuousStreaming: Boolean = false,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
) {
    /** First confirmed native start. Reattaching a provider or draining buffered audio never reopens this window. */
    @Volatile
    var recorderStartedAtMillis: Long? = null
        private set

    private val lastSpeechAt = AtomicLong(NO_SPEECH_AT)
    private val recording = AtomicBoolean(false)
    private val finishing = AtomicBoolean(false)
    private val postActionReadsRemaining = AtomicInteger(0)
    private val postActionDrainDeadline = AtomicLong(Long.MAX_VALUE)
    private val captureClosed = ConversationDictationCaptureSignal()
    private val recorderReleasing = AtomicBoolean(false)
    private val recorderReleased = AtomicBoolean(false)
    private val captureSealed = ConversationDictationCaptureSignal()
    private val captureThreadStarted = AtomicBoolean(false)
    private val discarded = AtomicBoolean(false)
    private val activeStream = AtomicReference<ConversationDictationCallerAudioStream?>(null)

    // Guarded by this capture's monitor together with stream attachment and settlement.
    private var pendingFailure: ConversationDictationCallerAudioFailure? = null

    /** A stop is sealing the capture; the controller will check whether a claimed chunk is truly final. */
    fun isFinishing(): Boolean = finishing.get()

    /** Starts capture once, or permits buffered audio to drain after the recorder has stopped. */
    @Suppress("ReturnCount")
    fun start(): Boolean {
        if (discarded.get()) return false
        if (captureClosed.published || finishing.get()) return buffer.hasPending
        if (recording.get()) return true
        if (!recording.compareAndSet(false, true)) return recording.get()
        val started =
            runCatching { device.start() }.isSuccess && device.recording
        if (!started) {
            recording.set(false)
            conversationDictationDiagnostic(
                "event=caller_audio_start_failed initialized=${device.initialized}",
            )
            releaseRecorder()
            return false
        }
        recorderStartedAtMillis = elapsedRealtime()
        val chunkSeconds = if (continuousStreaming) "45-60" else "10-15"
        val requestSeconds =
            if (continuousStreaming) CONTINUOUS_CALLER_AUDIO_SEGMENT_SECONDS else DEFAULT_REQUEST_SECONDS
        conversationDictationDiagnostic(
            "event=caller_audio_started sample_rate=$CALLER_AUDIO_SAMPLE_RATE_HZ " +
                "channels=$CALLER_AUDIO_CHANNEL_COUNT encoding=pcm16 chunk_seconds=$chunkSeconds " +
                "request_seconds=$requestSeconds buffer_seconds=$MAX_DICTATION_BUFFER_SECONDS",
        )
        captureThreadStarted.set(true)
        thread(name = "dictation-caller-audio-capture", isDaemon = true, block = ::capture)
        return true
    }

    /** Opens the serial provider stream, framing each request with [contextEdges] when declared. */
    @Synchronized
    @Suppress("ReturnCount")
    fun openProviderStream(
        onFailure: (ConversationDictationCallerAudioFailure) -> Unit,
        contextEdges: ConversationDictationContextEdges?,
        continuousStreaming: Boolean = this.continuousStreaming,
    ): ConversationDictationCallerAudioStream? {
        if (discarded.get()) return null
        val pipe = ConversationDictationAudioPipe.open() ?: return null
        val stream =
            ConversationDictationCallerAudioStream(
                this,
                pipe,
                buffer,
                pipeWriter,
                onFailure,
                contextEdges,
                continuousStreaming = continuousStreaming && contextEdges == null,
            )
        return if (activeStream.compareAndSet(null, stream)) {
            pendingFailure?.let(stream::reportFailure)
            stream
        } else {
            pipe.close()
            null
        }
    }

    /** Drains available recorder audio without waiting for fresh samples, then seals the final chunk. */
    fun finish(onClosed: () -> Unit) {
        onCaptureClosed(onClosed)
        synchronized(this) {
            if (!finishing.get()) {
                postActionReadsRemaining.set(POST_ACTION_CAPTURE_DRAIN_READS)
                postActionDrainDeadline.set(elapsedRealtime() + POST_ACTION_CAPTURE_DRAIN_MILLIS)
                finishing.set(true)
                conversationDictationDiagnostic("event=caller_audio_finish reason=stop")
                if (!recording.get()) {
                    buffer.finish()
                    releaseRecorder()
                }
            }
        }
    }

    /** Interrupts a recorder that exceeded its tail deadline, preserving all completed reads. */
    fun forceFinish(onClosed: () -> Unit) {
        onCaptureClosed(onClosed)
        synchronized(this) {
            finishing.set(true)
            postActionReadsRemaining.set(0)
            postActionDrainDeadline.set(0L)
            recording.set(false)
        }
        thread(name = "dictation-caller-audio-close", isDaemon = true) {
            runCatching(device::stop)
            val noProducer = !captureThreadStarted.get()
            if (noProducer) buffer.finish()
            releaseRecorder(sealed = noProducer)
            sealReleasedRecorderAfterGrace()
        }
    }

    /** Native release proves microphone closure even if a broken driver never returns its read. */
    private fun sealReleasedRecorderAfterGrace() {
        if (captureSealed.published || !recorderReleased.get()) return
        if (runCatching { Thread.sleep(FORCED_CAPTURE_SEAL_GRACE_MILLIS) }.isFailure) return
        synchronized(this) {
            if (!captureSealed.published && recorderReleased.get()) {
                // Preserve every read completed during the grace period. Later driver completions
                // are outside the bounded tail and cannot mutate the sealed recovery buffer.
                if (!discarded.get()) buffer.finish()
                conversationDictationDiagnostic("event=caller_audio_forced_seal reason=read_timeout")
                releaseRecorder()
            }
        }
    }

    /** Destroys volatile PCM after cancellation or logical-session completion. */
    @Synchronized
    fun discard(onClosed: () -> Unit = {}) {
        onCaptureClosed(onClosed)
        discarded.set(true)
        pendingFailure = null
        buffer.discard()
        activeStream.getAndSet(null)?.cancel(requeue = false)
        // Native stop/release can block; discard must never block the controller's main looper.
        forceFinish {}
    }

    /** Includes partial, queued, and in-flight audio until acknowledged or discarded. */
    fun hasPending(): Boolean = buffer.hasPending

    /** Wipes speech that already has its text; see [ConversationDictationAudioRequestLedger.forgetRecognized]. */
    fun forgetRecognized() = buffer.requests.forgetRecognized()

    /** Playing time of all audio still held, including a request in flight and recognized audio kept as context. */
    fun pendingMillis(): Long = synchronized(buffer) { buffer.bufferedBytes } * MILLIS_PER_SECOND / PCM_BYTES_PER_SECOND

    /** Parking requires both sealed samples and acknowledged native recorder release. */
    val closed: Boolean get() = captureClosed.published

    /** Measures quiet capture time only after actual PCM speech, independently of provider callbacks. */
    fun silenceMillis(): Long? =
        lastSpeechAt
            .get()
            .takeUnless { it == NO_SPEECH_AT }
            ?.let { (elapsedRealtime() - it).coerceAtLeast(0L) }

    /** Releases live-only quiet audio under the same lock that starts capture sealing. */
    @Synchronized
    internal fun acknowledgeWhileRecording(stream: ConversationDictationCallerAudioStream): Boolean =
        !finishing.get() && !discarded.get() && stream.acknowledge()

    /** Releases the generation lease without clearing a capture failure waiting for its successor. */
    @Synchronized
    internal fun streamSettled(stream: ConversationDictationCallerAudioStream) {
        activeStream.compareAndSet(stream, null)
    }

    /** Consumes a capture failure only after the controller accepts its owning generation. */
    @Synchronized
    internal fun acknowledgeFailure(failure: ConversationDictationCallerAudioFailure): Boolean =
        when {
            discarded.get() -> false
            failure.pipeOnly -> true
            pendingFailure == failure -> {
                pendingFailure = null
                true
            }
            else -> false
        }

    /**
     * Accepts the existing failure of an ended recorder, not a future one, so that its audio can be recognized.
     * Returns the cause so a live recording can report why its microphone stopped.
     */
    @Synchronized
    internal fun acknowledgeRetainedFailure(): ConversationDictationCallerAudioFailure? {
        if (!finishing.get() || recording.get()) return null
        return pendingFailure.also { pendingFailure = null }
    }

    /** The feeder shares the capture's monotonic clock, including deterministic stall tests. */
    internal fun elapsedRealtimeMillis(): Long = elapsedRealtime()

    /** Keeps a terminal failure until a current generation accepts it, rather than merely posting it. */
    @Synchronized
    private fun reportCaptureFailure(failure: ConversationDictationCallerAudioFailure) {
        if (discarded.get()) return
        if (pendingFailure == null) pendingFailure = failure
        pendingFailure?.let { activeStream.get()?.reportFailure(it) }
    }

    /** Records continuously across provider generations and seals the last read before closure. */
    private fun capture() {
        val samples = ShortArray(FRAMES_PER_READ)
        val encoded = ByteArray(FRAMES_PER_READ * BYTES_PER_FRAME)
        val progress = CallerAudioProgress(elapsedRealtime)
        var chunkHasSpeech = false
        var failure: ConversationDictationCallerAudioFailure? = null
        try {
            while (recording.get() && progress.stopReason == null) {
                // Keep an outstanding read, then drain the native buffer without recording a fresh tail.
                val blocking = !finishing.get()
                val read = device.read(samples, waitForSamples = blocking)
                if (read <= 0) {
                    progress.stopReason = "read=$read"
                    if (read < 0 || blocking) failure = unexpectedCaptureFailure()
                } else {
                    val peak = conversationDictationPeak(samples, read)
                    conversationDictationEncodePcm16(samples, read, encoded)
                    progress.listen(read, peak)
                    val silenced = progress.silentTooLong && !finishing.get() && device.silenced
                    synchronized(this) {
                        if (captureSealed.published) return@synchronized
                        if (silenced && !finishing.get()) progress.stopReason = SILENCED
                        // Keep completed reads until sealing, including reads that return after stop().
                        chunkHasSpeech = appendCapturedAudio(encoded, read, peak, progress, chunkHasSpeech)
                        if (postActionDrainComplete()) recording.set(false)
                    }
                }
            }
        } catch (_: RuntimeException) {
            progress.stopReason = "exception=RuntimeException"
            failure = unexpectedCaptureFailure()
        } catch (_: OutOfMemoryError) {
            // The buffer keeps every read it stored, so the recording ends as it does without room for more.
            onBufferFull(mayHoldSpeech = true, progress)
        } finally {
            samples.fill(0)
            encoded.fill(0)
            finishCaptureThread(progress, failure)
        }
    }

    /** Counts native tail reads only after Paste or Send has ended capture. */
    private fun postActionDrainComplete(): Boolean =
        finishing.get() &&
            (postActionReadsRemaining.decrementAndGet() <= 0 || elapsedRealtime() >= postActionDrainDeadline.get())

    private val canObserveFinalMute: Boolean
        get() = finishing.get() && !discarded.get() && !recorderReleasing.get()

    /** Seals retained PCM and reports a failure before potentially blocking native cleanup. */
    private fun finishCaptureThread(
        progress: CallerAudioProgress,
        failure: ConversationDictationCallerAudioFailure?,
    ) {
        val bufferFull = progress.stopReason == "buffer_full"
        val checkSilence = !bufferFull && progress.stopReason != SILENCED && failure == null
        val silenced = checkSilence && canObserveFinalMute && device.silenced
        synchronized(this) {
            val terminalFailure =
                when {
                    bufferFull -> ConversationDictationCallerAudioFailure.BufferFull
                    progress.stopReason == SILENCED -> ConversationDictationCallerAudioFailure.Silenced
                    failure != null -> failure
                    // Android may silence the last read before the live two-second check can see it.
                    silenced && canObserveFinalMute -> ConversationDictationCallerAudioFailure.Silenced
                    else -> null
                }
            // A terminated recorder can replay PCM while native release is still pending.
            finishing.set(true)
            recording.set(false)
            if (!discarded.get()) buffer.finish()
            if (!captureSealed.published) terminalFailure?.let(::reportCaptureFailure)
            captureSealed.publish()
        }
        runCatching(device::stop)
        releaseRecorder()
        progress.reportClosed(buffer.bufferedBytes)
    }

    /** A requested tail drain still records; only force-close/discard/sealing explains read errors. */
    @Synchronized
    private fun unexpectedCaptureFailure(): ConversationDictationCallerAudioFailure? =
        ConversationDictationCallerAudioFailure.CaptureFailed.takeIf {
            recording.get() && !discarded.get() && !captureSealed.published
        }

    /** Quiet words may hide in anything but digital silence, so only that may be left out without a visible stop. */
    private fun onBufferFull(
        mayHoldSpeech: Boolean,
        progress: CallerAudioProgress,
    ) {
        if (!mayHoldSpeech) {
            progress.recordSkipped(buffer.bufferedBytes)
            return
        }
        progress.stopReason = "buffer_full"
        conversationDictationDiagnostic(
            "event=caller_audio_backpressure bytes=${buffer.bufferedBytes} action=stop_capture",
        )
    }

    /** Appends one recorder read and seals a speech-bearing chunk at a natural sentence boundary. */
    private fun appendCapturedAudio(
        encoded: ByteArray,
        read: Int,
        peak: Float,
        progress: CallerAudioProgress,
        currentChunkHasSpeech: Boolean,
    ): Boolean {
        val bytes = read * BYTES_PER_FRAME
        val readHasSpeech = peak >= CALLER_AUDIO_SPEECH_PEAK
        val readHasSpeechEvidence = peak >= MIN_SPEECH_EVIDENCE_PEAK
        if (!buffer.append(encoded, bytes, hasSpeech = readHasSpeechEvidence)) {
            onBufferFull(readHasSpeechEvidence, progress)
            return currentChunkHasSpeech
        }

        if (readHasSpeech) lastSpeechAt.set(elapsedRealtime())
        progress.record(read, peak, buffer.bufferedBytes)
        val chunkHasSpeech = currentChunkHasSpeech || readHasSpeech
        val quietMillis = elapsedRealtime() - lastSpeechAt.get()
        val atSentenceBoundary = chunkHasSpeech && quietMillis >= SENTENCE_BOUNDARY_SILENCE_MILLIS
        val sealed =
            synchronized(this) {
                !finishing.get() && atSentenceBoundary && buffer.sealCurrentIfAtLeast(minSentenceChunkBytes)
            }
        if (sealed) {
            conversationDictationDiagnostic("event=caller_audio_chunk_sealed reason=silence")
        }
        return chunkHasSpeech && !sealed
    }

    /** Runs a closure observer once, including registration racing with recorder release. */
    internal fun onCaptureClosed(callback: () -> Unit) = captureClosed.observe(callback)

    /** An explicit Retry can read the complete buffer while native cleanup is still running. */
    internal fun onCaptureSealed(callback: () -> Unit) = captureSealed.observe(callback)

    /** Releases the device and delivers closure observers once across stop and cancellation races. */
    private fun releaseRecorder(sealed: Boolean = true) {
        if (sealed) captureSealed.publish()
        if (recorderReleasing.compareAndSet(false, true)) {
            val released = runCatching(device::release).isSuccess
            if (!released) {
                recorderReleasing.set(false)
                conversationDictationDiagnostic("event=caller_audio_release_failed")
                return
            }
            recorderReleased.set(true)
        }
        // The last read must be sealed, and native release must have returned, before
        // completion can drop microphone ownership or deliver the final transcript.
        if (captureSealed.published && recorderReleased.get()) captureClosed.publish()
    }

    companion object {
        private const val NO_SPEECH_AT = -1L

        /** Opens one logical capture without allocating a provider pipe yet. */
        fun open(
            sessionId: Long,
            continuousStreaming: Boolean = false,
        ): ConversationDictationCallerAudio? =
            openRecorder()?.let { recorder ->
                forDevice(productionCaptureDevice(recorder), sessionId, continuousStreaming)
            }

        /** Builds the buffer and segment sizes of one capture mode around any PCM source. */
        fun forDevice(
            device: ConversationDictationAudioCaptureDevice,
            sessionId: Long,
            continuousStreaming: Boolean,
        ): ConversationDictationCallerAudio {
            val buffer =
                if (continuousStreaming) {
                    ConversationDictationAudioChunkBuffer(
                        sessionId = sessionId,
                        chunkBytes = CONTINUOUS_SEGMENT_CHUNK_BYTES,
                        requestBytes = CONTINUOUS_SEGMENT_CHUNK_BYTES,
                        minimumTailBytes = CALLER_AUDIO_MINIMUM_TAIL_BYTES,
                        retainAnchor = false,
                    )
                } else {
                    ConversationDictationAudioChunkBuffer(
                        sessionId = sessionId,
                        minimumTailBytes = CALLER_AUDIO_MINIMUM_TAIL_BYTES,
                    )
                }
            return ConversationDictationCallerAudio(
                device = device,
                buffer = buffer,
                minSentenceChunkBytes =
                    if (continuousStreaming) CONTINUOUS_PAUSE_SEAL_BYTES else MIN_SENTENCE_CHUNK_BYTES,
                continuousStreaming = continuousStreaming,
            )
        }

        /** Returns only an initialized microphone recorder and releases failed allocations. */
        private fun openRecorder(): AudioRecord? {
            val recorder = runCatching(::buildRecorder).getOrNull()
            val ready = recorder?.state == AudioRecord.STATE_INITIALIZED
            if (!ready) {
                conversationDictationDiagnostic("event=caller_audio_open_failed state=${recorder?.state ?: "none"}")
                recorder?.let { runCatching(it::release) }
            }
            return recorder?.takeIf { ready }
        }

        /** Configures mono 16 kHz PCM16 capture with at least the platform minimum buffer size. */
        @SuppressLint("MissingPermission")
        private fun buildRecorder(): AudioRecord {
            val minimum =
                AudioRecord.getMinBufferSize(
                    CALLER_AUDIO_SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
            val requested = FRAMES_PER_READ * BYTES_PER_FRAME * BUFFER_READS
            return AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                CALLER_AUDIO_SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minimum, requested),
            )
        }
    }
}

private const val SILENCED = "silenced"
private const val DEFAULT_REQUEST_SECONDS = 30
private const val MIN_SENTENCE_CHUNK_SECONDS = 10
private const val MIN_SENTENCE_CHUNK_BYTES =
    CALLER_AUDIO_SAMPLE_RATE_HZ * BYTES_PER_FRAME * MIN_SENTENCE_CHUNK_SECONDS
private const val CONTINUOUS_PAUSE_SEAL_BYTES =
    CALLER_AUDIO_SAMPLE_RATE_HZ * BYTES_PER_FRAME * CONTINUOUS_CALLER_AUDIO_PAUSE_SEAL_SECONDS
private const val CONTINUOUS_SEGMENT_CHUNK_BYTES =
    CALLER_AUDIO_SAMPLE_RATE_HZ * BYTES_PER_FRAME * CONTINUOUS_CALLER_AUDIO_SEGMENT_SECONDS
private const val SENTENCE_BOUNDARY_SILENCE_MILLIS = 500L
