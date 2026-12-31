package dev.ipf.whitenoise.android.audio

import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val SAMPLES_PER_SECOND = 16_000
private const val BYTES_PER_SECOND = 32_000
private const val SEGMENT_BYTES = 60 * BYTES_PER_SECOND

/** More than the 90 seconds of unrecognized audio that once ended a recording. */
private const val SAMPLES_BEFORE_PASTE = 130 * SAMPLES_PER_SECOND

/** Four reads, which are fewer than a finishing recording still accepts. */
private const val SAMPLES_WITH_TAIL = SAMPLES_BEFORE_PASTE + 4 * SAMPLES_PER_SECOND / 10
private const val POSITION_BITS = 14
private const val POSITION_MASK = (1 shl POSITION_BITS) - 1

/** Keeps every sample far above the level that counts as speech. */
private const val LOUD = 1 shl POSITION_BITS
private const val WAIT_SECONDS = 30L

/**
 * A speech service that answers nothing for more than 90 seconds of audio must cost no word of a long dictation.
 *
 * The controller, its timers, the capture thread, the audio buffer, the pipe and the main looper are the real ones.
 * Only the microphone and the speech service are replaced, so no speech app is needed.
 */
@RunWith(AndroidJUnit4::class)
class SlowRecognizerDictationDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val main = Handler(Looper.getMainLooper())
    private val recorder = FastRecorder()
    private val answersAllowed = CountDownLatch(1)
    private val drafted = CountDownLatch(1)
    private val heard = mutableListOf<ShortArray>()
    private var draft = TextFieldValue("")
    private var revision = 0L
    private val controller =
        onMain {
            ConversationDictationController(
                platform = SlowServicePlatform(),
                readDraft = { _, _ -> ConversationDictationDraftSnapshot(draft, revision) },
                writeDraft = { _, _, _, value ->
                    draft = value
                    drafted.countDown()
                    ++revision
                },
                providerDisclosureAccepted = { true },
            )
        }

    /** Ends every thread of the test, also after a failed assertion. */
    @After
    fun tearDown() {
        answersAllowed.countDown()
        recorder.stop()
        onMain { controller.cancel() }
    }

    /** Every recorded sample must reach the service once and in order, and the text of every piece the draft. */
    @Test
    fun recordingOutlivesTheSilentServiceAndPasteKeepsEveryWord() {
        assertTrue(onMain { controller.requestStart("account", "chat", draft) })
        assertTrue("the recorder never got ahead", recorder.pausedOrStopped.await(WAIT_SECONDS, TimeUnit.SECONDS))
        val recording = onMain { controller.state }
        assertTrue(
            "recording ended after ${recorder.delivered / SAMPLES_PER_SECOND} s: $recording",
            recording is ConversationDictationState.Listening,
        )

        onMain { controller.paste() }
        recorder.tailAllowed.countDown()
        answersAllowed.countDown()
        val written = drafted.await(WAIT_SECONDS, TimeUnit.SECONDS)

        val ended = onMain { controller.state }
        assertTrue("no text was pasted: $ended", written)
        assertEquals(ConversationDictationState.Idle, ended)
        assertTrue("requests to the service: ${heard.size}", heard.size > 1)
        val received = heard.fold(ShortArray(0)) { all, piece -> all + piece }
        assertArrayEquals(ShortArray(recorder.delivered, ::sampleAt), received)
        assertEquals((0..SAMPLES_BEFORE_PASTE / SAMPLES_PER_SECOND).joinToString(" "), draft.text)
    }

    /** Runs [block] on the main thread, which owns the controller, and returns its result. */
    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }

    /** Uses the production owner of the recording; only the way to a real speech service is missing. */
    private inner class SlowServicePlatform : ConversationDictationPlatform {
        private val captures =
            ConversationDictationCaptureOwner {
                ConversationDictationCallerAudio(
                    device = recorder,
                    buffer =
                        ConversationDictationAudioChunkBuffer(
                            sessionId = 1L,
                            chunkBytes = SEGMENT_BYTES,
                            requestBytes = SEGMENT_BYTES,
                            minimumTailBytes = CALLER_AUDIO_MINIMUM_TAIL_BYTES,
                            retainAnchor = false,
                        ),
                    continuousStreaming = true,
                )
            }

        /** Starts a recording of its own for each dictation. */
        override fun beginCaptureSession() = captures.beginSession()

        /** Granted without asking Android, because no real microphone is opened. */
        override fun hasRecordAudioPermission(): Boolean = true

        override fun recognitionAvailable(): Boolean = true

        /** Makes White Noise record by itself, which is the only mode that buffers audio for a slow service. */
        override fun callerAudioRequirement() = ConversationDictationCallerAudioRequirement.Supported

        /** Tells the controller whether recorded audio still waits for an answer. */
        override fun callerAudioHasPending(): Boolean = captures.hasPending()

        /** Keeps the audio of a failed recording for Retry, as the app does. */
        override fun parkCallerAudio(): ConversationDictationParkedAudio? = captures.park()

        /** How long the synthetic microphone has been quiet. */
        override fun callerAudioSilenceMillis(): Long? = captures.silenceMillis()

        /** Ends the recording and keeps its audio for the service. */
        override fun finishCallerAudioCapture(onClosed: () -> Unit): Boolean = captures.finish(onClosed)

        override fun forceCallerAudioCaptureClosure(onClosed: () -> Unit): Boolean = captures.forceClose(onClosed)

        /** Ends the recording and drops its audio. */
        override fun discardCallerAudio(onClosed: () -> Unit): Boolean = captures.discard(onClosed)

        /** Opens the pipe of one request the way the production platform does. */
        override fun createSession(listener: ConversationDictationRecognitionListener): SlowSession {
            val capture = checkNotNull(captures.acquire())
            val failure = mainThreadDictationCallerAudioFailure(listener, capture::acknowledgeFailure)
            return SlowSession(checkNotNull(capture.openProviderStream(failure, contextEdges = null)), listener)
        }
    }

    /** One request to a service that reads its audio at once, but keeps the text until [answersAllowed]. */
    private inner class SlowSession(
        private val stream: ConversationDictationCallerAudioStream,
        private val listener: ConversationDictationRecognitionListener,
    ) : ConversationDictationRecognitionSession {
        private val completion = ConversationDictationCallerAudioCompletionBarrier { main.post(it) }

        /** Takes a descriptor of its own, as a service in another process does, and reports readiness. */
        override fun start() {
            check(stream.start(waitForProvider = true)) { "no audio to recognize" }
            val audio = ParcelFileDescriptor.AutoCloseInputStream(stream.providerEnd.dup())
            thread(name = "slow-speech-service", isDaemon = true) { recognize(audio) }
            main.post {
                stream.closeProviderEnd()
                stream.allowProviderAudio()
                listener.onReady()
            }
        }

        /** Answers with the number of every second whose first sample is in this request. */
        private fun recognize(audio: ParcelFileDescriptor.AutoCloseInputStream) {
            val pcm = ByteBuffer.wrap(audio.use { it.readBytes() }).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val samples = ShortArray(pcm.remaining()).also(pcm::get)
            val text =
                (0 until samples.size - 1 step 2)
                    .map { positionAt(samples, it) }
                    .filter { it % SAMPLES_PER_SECOND == 0 }
                    .joinToString(" ") { (it / SAMPLES_PER_SECOND).toString() }
            answersAllowed.await()
            completion.deliver(
                { closed -> stream.endFeedAfterProviderTerminal { closed() } },
                stream::onCaptureClosed,
            ) {
                heard += samples
                listener.onResult(text)
            }
        }

        override fun stop() = stop {}

        /** Paste ends only the recording; the answer then waits until its last samples are in the buffer. */
        override fun stop(onAudioCaptureFinished: () -> Unit) {
            completion.requireCaptureClosure()
            stream.finishCapture { main.post(onAudioCaptureFinished) }
        }

        /** Returns unanswered audio to the buffer. */
        override fun cancel() = stream.cancel()

        /** A request that is gone must not answer any more. */
        override fun destroy() {
            completion.retire()
            stream.cancel()
            stream.closeProviderEnd()
        }

        /** The audio that the next answer settles. */
        override fun callerAudioRequest(): ConversationDictationAudioRequest? = stream.request()

        override fun callerAudioRequestVersion(): String? = stream.requestVersion()

        /** Settles through the real ledger, so lost or repeated audio is a fault of the app and not of this fake. */
        override fun acknowledgeCallerAudio(transcript: String) = stream.acknowledge(transcript)

        override fun callerAudioChunkId(): Long? = stream.chunkId()

        override fun callerAudioContainsSpeech(): Boolean? = stream.containsSpeech()

        /** Only a request that got all of its audio may settle it. */
        override fun callerAudioFullyFed(): Boolean = stream.fullyFed()

        override fun callerAudioIsFinalChunk(): Boolean = stream.isFinalChunk()

        /** Returns the audio of an unanswered request to the buffer. */
        override fun retryCallerAudio(): Boolean = stream.retry()

        /** Tells the controller to settle audio before it accepts a text. */
        override fun usesCallerAudioCapture(): Boolean = true
    }

    /** A microphone that delivers as fast as it is read, but keeps its last samples until the test has tapped Paste. */
    private class FastRecorder : ConversationDictationAudioCaptureDevice {
        val pausedOrStopped = CountDownLatch(1)
        val tailAllowed = CountDownLatch(1)
        private val stopped = CountDownLatch(1)

        @Volatile var delivered = 0
            private set
        override val initialized = true
        override val recording: Boolean get() = stopped.count > 0L

        override fun start() = Unit

        /** Blocks without audio, as a real recorder does; an empty blocking read would mean that it is broken. */
        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int {
            if (delivered == SAMPLES_BEFORE_PASTE) {
                pausedOrStopped.countDown()
                tailAllowed.await()
            }
            if (delivered == SAMPLES_WITH_TAIL && waitForSamples) stopped.await()
            val size = if (recording) minOf(target.size, SAMPLES_WITH_TAIL - delivered) else 0
            repeat(size) { target[it] = sampleAt(delivered + it) }
            delivered += size
            return size
        }

        /** Releases a waiting read and tells the test that no more audio will come. */
        override fun stop() {
            stopped.countDown()
            tailAllowed.countDown()
            pausedOrStopped.countDown()
        }

        override fun release() = Unit
    }
}

/** Two samples together hold the number of their pair, so audio can neither move nor vanish unnoticed. */
private fun sampleAt(position: Int): Short {
    val pair = position / 2
    val part = if (position % 2 == 0) pair else pair shr POSITION_BITS
    return (LOUD or (part and POSITION_MASK)).toShort()
}

/** Reads back the position of the pair that begins at [index]. */
private fun positionAt(
    samples: ShortArray,
    index: Int,
): Int {
    val low = samples[index].toInt() and POSITION_MASK
    val high = samples[index + 1].toInt() and POSITION_MASK
    return ((high shl POSITION_BITS) or low) * 2
}
