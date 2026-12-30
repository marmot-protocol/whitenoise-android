package dev.ipf.whitenoise.android.audio

import android.os.Looper
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

/**
 * A recording that waits behind another chat's dictation can end by itself. The recorder keeps that failure for the
 * first request, which only comes when the recording is promoted. Uses the real recorder owner, buffer and stream.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationDictationCutShortFollowUpTest {
    private val captures = mutableListOf<ConversationDictationCallerAudio>()
    private val heard = ByteArrayOutputStream()
    private val drafts = mutableMapOf<String, TextFieldValue>()
    private val sent = mutableListOf<String>()
    private var lostMicrophone = false
    private var session: StreamSession? = null
    private val owner = ConversationDictationCaptureOwner { newCapture().also { captures += it } }
    private val first = ConversationDictationTarget("a", "first", TextFieldValue(), 0L, ConversationDictationMode.InApp)
    private val controller =
        ConversationDictationController(
            platform = Platform(),
            readDraft = { _, group -> ConversationDictationDraftSnapshot(drafts[group] ?: TextFieldValue(), 0L) },
            writeDraft = { _, group, _, value ->
                drafts[group] = value
                0L
            },
            providerDisclosureAccepted = { true },
            markProviderDisclosureAccepted = {},
            scheduleTimeout = { _, _ -> ConversationDictationTimeoutHandle {} },
            targetValidationScope = CoroutineScope(Dispatchers.Unconfined),
            sendTranscriptIfOriginUnchanged = { request ->
                request.beginDispatch().also { if (it) sent += request.payload }
            },
        ).apply {
            nextSessionId = 1L
            state = ConversationDictationState.Processing(1L, first)
            finishRequested = true
            foregroundMicrophoneRequired = false
        }

    /** Ends the threads of the recorder and the stream. */
    @After
    fun tearDown() {
        captures.forEach { it.discard {} }
    }

    /** The controller heard of the full buffer while the recording still waited for its turn. */
    @Test
    fun fullBufferKnownBeforeItsTurnStillDrains() = assertDrains(lost = false, reported = true)

    /** The recording gets its turn before the controller hears of the full buffer. */
    @Test
    fun fullBufferUnknownAtItsTurnStillDrains() = assertDrains(lost = false, reported = false)

    /** The controller heard of the lost microphone while the recording still waited for its turn. */
    @Test
    fun lostMicrophoneKnownBeforeItsTurnStillDrains() = assertDrains(lost = true, reported = true)

    /** The recording gets its turn before the controller hears of the lost microphone. */
    @Test
    fun lostMicrophoneUnknownAtItsTurnStillDrains() = assertDrains(lost = true, reported = false)

    /** Whatever ended the recorder, the words before it reach the draft without a tap on Retry. */
    private fun assertDrains(
        lost: Boolean,
        reported: Boolean,
    ) {
        queueRecordingThatEnds(lost, reported)

        controller.complete(first)
        answer("spoken")

        assertEquals("spoken", drafts["second"]?.text)
        assertEquals(ConversationDictationState.Idle, controller.state)
        assertEquals(RECORDED.toList(), heard.toByteArray().toList())
    }

    /** Send meant the whole message. Without its end it waits in the draft, where the person can finish or send it. */
    @Test
    fun sendOfARecordingThatEndedByItselfWaitsForReview() {
        queueRecordingThatEnds(lost = false, reported = false)
        controller.send()
        assertEquals(
            ConversationDictationDeliveryMode.SendOnFinish,
            controller.followUp.queue
                .single()
                .mode,
        )

        controller.complete(first)
        answer("spoken")

        assertTrue("$sent", sent.isEmpty())
        assertEquals("spoken", drafts["second"]?.text)
    }

    /** Queues a recording that ends by itself. [reported] says whether the controller hears of it before its turn. */
    private fun queueRecordingThatEnds(
        lost: Boolean,
        reported: Boolean,
    ) {
        lostMicrophone = lost
        assertTrue(controller.queueDictation("a", "second", null))
        awaitCondition { captures.last().closed }
        if (reported) shadowOf(Looper.getMainLooper()).idle()
        val phase =
            controller.followUp.queue
                .single()
                .phase
        assertEquals(reported, phase == ConversationDictationFollowUpOwner.Phase.Sealed)
    }

    /** Lets the service answer once it has received the whole request. */
    private fun answer(text: String) {
        awaitCondition("the request never got its audio: ${controller.state}") {
            shadowOf(Looper.getMainLooper()).idle()
            session?.stream?.fullyFed() == true || controller.state is ConversationDictationState.Failed
        }
        assertNotEquals("no request", null, session)
        session?.listener?.onResult(text)
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Records [RECORDED] into a buffer that has no room for more. */
    private fun newCapture() =
        ConversationDictationCallerAudio(
            device = EndingRecorder(lostMicrophone),
            buffer =
                ConversationDictationAudioChunkBuffer(
                    sessionId = 2L,
                    chunkBytes = RECORDED.size,
                    maxBufferedBytes = RECORDED.size,
                ),
            pipeWriter = { _, source, offset, length ->
                heard.write(source, offset, length)
                length
            },
        )

    /** Delivers [RECORDED] and then fails, or goes on until the buffer is full. */
    private class EndingRecorder(
        private val fails: Boolean,
    ) : ConversationDictationAudioCaptureDevice {
        private var delivered = false
        override val initialized = true
        override val recording = true

        override fun start() = Unit

        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int {
            if (delivered && fails) return -1
            delivered = true
            target.fill(LOUD, 0, RECORDED.size / 2)
            return RECORDED.size / 2
        }

        override fun stop() = Unit

        override fun release() = Unit
    }

    /** Gives the controller the real owner of the recordings. */
    private inner class Platform : ConversationDictationPlatform {
        override fun hasRecordAudioPermission() = true

        override fun recognitionAvailable() = true

        /** Makes White Noise record by itself, so the recorder can end before the service is done. */
        override fun callerAudioRequirement() = ConversationDictationCallerAudioRequirement.Supported

        override fun followUpCaptureSupported() = true

        /** Hands the real recorders to the queue. */
        override fun followUpCaptures() = owner

        override fun callerAudioHasPending() = owner.hasPending()

        /** Asks the real recorder, which knows whether it ended by itself. */
        override fun acknowledgeRetainedCallerAudioFailure() = owner.acknowledgeRetainedFailure()

        /** Ends the recording but keeps its audio. */
        override fun finishCallerAudioCapture(onClosed: () -> Unit) = owner.finish(onClosed)

        /** Ends the recording and drops its audio. */
        override fun discardCallerAudio(onClosed: () -> Unit) = owner.discard(onClosed)

        /** Attaches a request to the recording, which is when the recorder tells its kept failure. */
        override fun createSession(listener: ConversationDictationRecognitionListener): StreamSession {
            val capture = checkNotNull(owner.acquire(allowCreate = false))
            val failure = mainThreadDictationCallerAudioFailure(listener, capture::acknowledgeFailure)
            val stream = checkNotNull(capture.openProviderStream(failure, contextEdges = null))
            return StreamSession(stream, listener).also { session = it }
        }
    }

    /** One request to a service that listens at once and answers when the test says so. */
    private class StreamSession(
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

    private companion object {
        const val LOUD: Short = 0x4000

        /** The PCM of one read. */
        val RECORDED = byteArrayOf(0, 0x40, 0, 0x40)
    }
}
