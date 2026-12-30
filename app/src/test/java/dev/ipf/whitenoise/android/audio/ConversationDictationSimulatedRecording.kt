package dev.ipf.whitenoise.android.audio

import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertArrayEquals
import java.io.ByteArrayOutputStream

private const val STEP_MILLIS = 1_000L
private const val STEP_BYTES = PCM_BYTES_PER_SECOND
private const val SAMPLES_PER_STEP = CALLER_AUDIO_SAMPLE_RATE_HZ

/** How a simulated speech service behaves. [speed] is seconds of audio decoded in one second. */
internal data class SimulatedService(
    val speed: Double,
    var readyDelayMillis: Long = 0L,
    /** Failures of the next requests, in order. */
    val failures: ArrayDeque<ConversationDictationFailure> = ArrayDeque(),
    var hangs: Boolean = false,
    /** A service that works on the audio before it says that it is ready. */
    val readsBeforeReady: Boolean = false,
    /** Whether a failure of this service is one that only the user can solve. */
    val needsSetup: Boolean = false,
    /** The app hears of the broken pipe before the failure that broke it. */
    val breaksPipeFirst: Boolean = false,
)

/**
 * A recording in the continuous mode with the real audio buffer, the real controller and virtual time. The service
 * starts to decode a segment only when it is complete, which is slower than a service that listens along. It writes the
 * number of every second it was given, so a missing or repeated second shows in the text.
 */
internal class ConversationDictationSimulatedRecording(
    harness: ConversationDictationControllerHarness,
    val service: SimulatedService,
    replyAvailable: () -> Boolean = { true },
) {
    val buffer =
        ConversationDictationAudioChunkBuffer(
            sessionId = 1L,
            chunkBytes = CONTINUOUS_CALLER_AUDIO_SEGMENT_SECONDS * PCM_BYTES_PER_SECOND,
            requestBytes = CONTINUOUS_CALLER_AUDIO_SEGMENT_SECONDS * PCM_BYTES_PER_SECOND,
            minimumTailBytes = CALLER_AUDIO_MINIMUM_TAIL_BYTES,
            retainAnchor = false,
            memory = ConversationDictationAudioMemory(MAX_DICTATION_BUFFER_BYTES),
        )
    private val platform = SimulatedPlatform()
    val fixture =
        with(harness) {
            fixture(
                draft = TextFieldValue(""),
                platform = platform,
                targetReplyAvailable = { replyAvailable() },
            )
        }
    val controller get() = fixture.controller
    val state get() = controller.state
    var recordedSeconds = 0
        private set
    var mostBufferedBytes = 0
        private set
    var requests = 0
        private set

    /** Recognizers created so far, one per request to the service. */
    var recognizers = 0
        private set

    /** Set when the recorder dies by itself. */
    var recorderEnded = false
    private var full = false
    private var active: SimulatedSession? = null

    /** Starts with an empty chat draft, so [draftSeconds] reads only recognized text. */
    fun start(replyToMessageIdHex: String? = null) {
        val key = ConversationDictationControllerHarness.key()
        controller.requestStart(key.first, key.second, TextFieldValue(""), replyToMessageIdHex)
    }

    /** Records one second of speech after another for as long as the controller records. */
    fun record(seconds: Int) =
        repeat(seconds) {
            if (state.isRecording) {
                if (!recorderEnded) capture()
                step()
            }
        }

    /** Lets the service work until the controller comes to rest, or fails the test after [maxHours]. */
    fun settle(maxHours: Int = 4) {
        repeat(maxHours * 3_600) {
            if (state is ConversationDictationState.Idle || state is ConversationDictationState.Failed) return
            step()
        }
        error("dictation never ended: $state")
    }

    /** The seconds of speech in the chat's draft. */
    fun draftSeconds(): List<Int> {
        val text = fixture.drafts.getValue(ConversationDictationControllerHarness.key()).text
        return text.split(' ').filter(String::isNotBlank).map(String::toInt)
    }

    /** Adds one second of audio, or ends the recorder as the real one does when the buffer refuses it. */
    private fun capture() {
        if (full) return
        val pcm = secondOfPcm(recordedSeconds)
        if (buffer.append(pcm, pcm.size, hasSpeech = true)) {
            recordedSeconds += 1
            mostBufferedBytes = maxOf(mostBufferedBytes, buffer.bufferedBytes)
        } else {
            full = true
            buffer.finish()
            active?.listener?.onCallerAudioFailure(ConversationDictationCallerAudioFailure.BufferFull) { true }
        }
    }

    /** The service reports that speech ended, and still owes its text. */
    fun endOfSpeech() = checkNotNull(active).listener.onEndOfSpeech()

    /** Moves virtual time by one second; the service acts before the controller's timers of that second. */
    fun step() {
        active?.work()
        fixture.scheduler.advanceBy(STEP_MILLIS)
    }

    private val ConversationDictationState.isRecording: Boolean
        get() =
            this is ConversationDictationState.Starting ||
                this is ConversationDictationState.Listening ||
                this is ConversationDictationState.Processing

    private inner class SimulatedPlatform :
        ConversationDictationControllerHarness.FakePlatform(
            callerAudio = ConversationDictationCallerAudioRequirement.Supported,
        ) {
        init {
            audioBuffer = buffer
        }

        override fun createSession(listener: ConversationDictationRecognitionListener) = SimulatedSession(listener)

        /** Computed from the real buffer, because the answer limits of the controller depend on it. */
        override fun callerAudioPendingMillis(): Long = buffer.bufferedBytes / 32L

        /** Only a recorder that died by itself; a normal finish goes through [finishCallerAudioCapture]. */
        override fun callerAudioCaptureEnded(): Boolean = recorderEnded

        /** Returns false when nothing was recorded, which is how the real platform reports that no recorder is left. */
        override fun discardCallerAudio(onClosed: () -> Unit): Boolean {
            if (recordedSeconds == 0) return false
            buffer.discard()
            onClosed()
            return true
        }

        /** Closes the recorder at once, unlike a real one, which first writes its last samples. */
        override fun finishCallerAudioCapture(onClosed: () -> Unit): Boolean {
            buffer.finish()
            onClosed()
            return true
        }
    }

    private inner class SimulatedSession(
        val listener: ConversationDictationRecognitionListener,
    ) : ConversationDictationRecognitionSession {
        private val createdAt = fixture.scheduler.now()
        private var ready = false
        private var ended = false
        private var request: ConversationDictationAudioRequest? = null
        private var doneAt = 0L
        private var reported: ConversationDictationFailure? = null

        init {
            active = this
            recognizers += 1
        }

        override fun start() {
            if (recorderEnded && !buffer.hasPending) throw ConversationDictationCaptureUnavailableException()
        }

        /** One look at the clock, as the service's own threads would do it. */
        fun work() {
            val now = fixture.scheduler.now()
            if (ended || service.hangs) return
            val readyNow = !ready && now - createdAt >= service.readyDelayMillis
            if (readyNow) {
                ready = true
                listener.onReady()
            }
            if (readyNow || !(ready || service.readsBeforeReady)) return
            if (request == null) {
                claim(now)
            } else if (now >= doneAt) {
                ended = true
                answer()
            }
        }

        /** Takes the next segment and either fails it at once or decides when its text will be done. */
        private fun claim(now: Long) {
            val claimed = buffer.requests.pollRequest() ?: return
            request = claimed
            requests += 1
            val failure = service.failures.removeFirstOrNull()
            if (failure != null) {
                ended = true
                reported = failure
                if (service.breaksPipeFirst) {
                    release()
                    listener.onCallerAudioFailure(ConversationDictationCallerAudioFailure.PipeFailed) { true }
                }
                takeReportedFailure(listener::onError)
            } else {
                doneAt = now + (claimed.chunk.pcm.size / 32L / service.speed).toLong()
            }
        }

        /** Gives the failure away once, so the ordinary report does not repeat one that was taken. */
        override fun takeReportedFailure(onFailure: (ConversationDictationFailure) -> Unit): Boolean {
            val failure = reported ?: return false
            reported = null
            onFailure(failure)
            return true
        }

        /** Writes the number of each second in the segment by its position, if its audio still is that second. */
        private fun answer() {
            val chunk = checkNotNull(request).chunk
            val seconds = (chunk.firstSample until chunk.lastSampleExclusive step SAMPLES_PER_STEP.toLong())
            val numbers = seconds.map { (it / SAMPLES_PER_STEP).toInt() }
            val recorded = ByteArrayOutputStream().apply { numbers.forEach { write(secondOfPcm(it)) } }
            assertArrayEquals(recorded.toByteArray(), chunk.pcm)
            listener.onEndOfSpeech()
            listener.onResult(numbers.joinToString(" "))
        }

        /** Returns unanswered audio to the buffer. Without this, a cancelled request would lose its segment. */
        private fun release() {
            ended = true
            request?.let { buffer.retry(it.chunk.chunkId) }
            request = null
        }

        override fun stop() = buffer.finish()

        override fun cancel() = release()

        override fun destroy() = release()

        override fun callerAudioRequest(): ConversationDictationAudioRequest? = request

        /** Settles through the real ledger, so lost or repeated seconds are faults of the app and not of this fake. */
        override fun acknowledgeCallerAudio(transcript: String): ConversationDictationAudioSettlement? =
            request?.let { buffer.requests.acknowledge(it, transcript) }.also { request = null }

        /** Puts the same segment back at the head of the queue; false when it is already settled or returned. */
        override fun retryCallerAudio(): Boolean {
            val held = request ?: return false
            request = null
            return buffer.retry(held.chunk.chunkId)
        }

        override fun callerAudioChunkId(): Long? = request?.chunk?.chunkId

        override fun callerAudioContainsSpeech(): Boolean? = request?.chunk?.hasSpeech

        /** A claimed segment counts as fully written; broken pipes are covered by the stream tests. */
        override fun callerAudioFullyFed(): Boolean = request != null

        override fun callerAudioIsFinalChunk(): Boolean = request?.let { buffer.isFinalChunk(it.chunk.chunkId) } == true

        override fun usesCallerAudioCapture(): Boolean = true

        /** Applies to every failure of the service, which real sessions decide per error code. */
        override fun needsSetup(): Boolean = service.needsSetup

        /** The pipe holds the first four seconds, as in the real stream. */
        override fun callerAudioIsRead(): Boolean {
            val pastThePipe = buffer.bufferedBytes > PIPE_SECONDS * STEP_BYTES
            return service.readsBeforeReady && !service.hangs && pastThePipe
        }
    }

    private companion object {
        /** One second of audible PCM that differs from the seconds around it. */
        fun secondOfPcm(second: Int) = ByteArray(STEP_BYTES) { (AUDIBLE + second % 64).toByte() }

        const val AUDIBLE = 32
        const val PIPE_SECONDS = 4
    }
}
