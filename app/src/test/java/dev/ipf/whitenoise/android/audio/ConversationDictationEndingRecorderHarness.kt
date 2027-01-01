package dev.ipf.whitenoise.android.audio

import android.os.Looper
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.util.concurrent.CountDownLatch

/**
 * A chat that still finishes its message while the next recording ends by itself. Uses the real recorder owner,
 * buffer and stream; the test answers for the speech service and lets timers pass.
 */
internal abstract class ConversationDictationEndingRecorderHarness {
    protected val captures = mutableListOf<ConversationDictationCallerAudio>()
    protected val heard = ByteArrayOutputStream()
    protected val drafts = mutableMapOf<String, TextFieldValue>()
    protected val sent = mutableListOf<String>()
    protected var lostMicrophone = false
    protected var silencedMicrophone = false

    /** How often the recorder delivers [RECORDED] before it waits. Each time is one request to the service. */
    protected var phrases = 1

    /** Whether Android hands out the microphone, and how often it was given back. */
    protected var microphoneFree = true
    protected var releases = 0
    protected var session: DictationStreamSession? = null

    /** The recorder delivers its words at once and then waits for this before it goes on. */
    protected var recorderGoesOn = CountDownLatch(0)
    protected val releaseStarted = CountDownLatch(1)
    protected var releaseAllowed = CountDownLatch(0)

    /** The answer the first chat's send waits for: whether it is handed over. */
    protected val firstSend = CompletableDeferred<Boolean>()

    /** No draft can be written, so recognized words exist only in the dictation. */
    protected var draftsRefused = false

    /** Whether the foreground service is ready at once. If not, the test calls [serviceReady]. */
    protected var serviceStartsAtOnce = true
    protected var serviceReady: () -> Unit = {}
    protected val timers = mutableListOf<Pair<Long, () -> Unit>>()
    protected val owner = ConversationDictationCaptureOwner { newCapture().also { captures += it } }
    protected val platform = DictationRecorderPlatform(owner) { session = it }
    protected val first =
        ConversationDictationTarget("a", "first", TextFieldValue(), 0L, ConversationDictationMode.InApp)
    protected val controller =
        ConversationDictationController(
            platform = platform,
            readDraft = { _, group -> ConversationDictationDraftSnapshot(drafts[group] ?: TextFieldValue(), 0L) },
            writeDraft = { _, group, _, value ->
                if (draftsRefused) {
                    null
                } else {
                    drafts[group] = value
                    0L
                }
            },
            providerDisclosureAccepted = { true },
            tryAcquireMicrophone = { microphoneFree },
            releaseMicrophone = { releases += 1 },
            markProviderDisclosureAccepted = {},
            startDurableSession = { _, ready ->
                serviceReady = ready
                if (serviceStartsAtOnce) ready()
                true
            },
            scheduleTimeout = { delay, action ->
                timers += delay to action
                ConversationDictationTimeoutHandle {}
            },
            targetValidationScope = CoroutineScope(Dispatchers.Unconfined),
            sendTranscriptIfOriginUnchanged = { request ->
                if (request.groupIdHex == "first" && !firstSend.await()) {
                    if (request.reserveDispatch()) request.onDispatchRejectedBeforeTransport()
                    false
                } else {
                    val accepted = request.beginDispatch()
                    if (accepted) sent += request.payload
                    accepted.also { if (it) request.onPendingShown() }
                }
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
        recorderGoesOn.countDown()
        releaseAllowed.countDown()
        captures.forEach { it.discard {} }
    }

    /** A recorder counts as closed just before it tells its observers, so this waits for the last of them. */
    private fun letRecorderEnd() {
        val told = CountDownLatch(1)
        captures.last().onCaptureClosed(told::countDown)
        recorderGoesOn.countDown()
        assertTrue("the recorder never ended", told.opensWithinHangGuard())
    }

    /** Queues a recording that ends by itself. [reported] says whether the controller hears of it before its turn. */
    protected fun queueRecordingThatEnds(
        lost: Boolean,
        reported: Boolean,
    ) {
        lostMicrophone = lost
        // A recorder that ended before it was queued would tell the controller at once.
        recorderGoesOn = CountDownLatch(1)
        assertTrue(controller.queueDictation("a", "second", null))
        letRecorderEnd()
        if (reported) shadowOf(Looper.getMainLooper()).idle()
        val phase =
            controller.followUp.queue
                .single()
                .phase
        assertEquals(reported, phase == ConversationDictationFollowUpOwner.Phase.Sealed)
    }

    /** Gives a queued recording its turn while its recorder is still open. */
    protected fun promoteWhileRecording(lost: Boolean) {
        lostMicrophone = lost
        recorderGoesOn = CountDownLatch(1)
        assertTrue(controller.queueDictation("a", "second", null))
        controller.complete(first)
        assertFalse("still recording", controller.finishRequested || captures.last().closed)
    }

    /** The recorder ends by itself. [reported] says whether the controller hears of it at once. */
    protected fun endRecorder(reported: Boolean = true) {
        letRecorderEnd()
        if (reported) shadowOf(Looper.getMainLooper()).idle()
    }

    /** The service refuses the first request while the recorder is open, and the next one waits. */
    protected fun serviceIsBusy() {
        awaitCondition("the recording never got its request") {
            shadowOf(Looper.getMainLooper()).idle()
            session?.stream?.fullyFed() == true
        }
        timers.clear()
        heard.reset()
        requireNotNull(session).also { session = null }.listener.onError(ConversationDictationFailure.RecognizerBusy)
    }

    /** Lets the wait before the next request pass, and with it every shorter one. */
    protected fun passFirstRetry() {
        ShadowSystemClock.advanceBy(Duration.ofMillis(FIRST_RETRY_MILLIS))
        timers.filter { it.first <= FIRST_RETRY_MILLIS }.forEach { it.second() }
    }

    /** Lets the service answer once it has received the whole request. */
    protected fun answer(text: String) {
        awaitCondition("the request never got its audio: ${controller.state}") {
            shadowOf(Looper.getMainLooper()).idle()
            session?.stream?.fullyFed() == true || controller.state is ConversationDictationState.Failed
        }
        assertNotEquals("no request", null, session)
        session?.listener?.onResult(text)
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Records [RECORDED] [phrases] times into a buffer that has no room for more. */
    private fun newCapture() =
        ConversationDictationCallerAudio(
            device =
                EndingRecorder(
                    phrases,
                    lostMicrophone,
                    silencedMicrophone,
                    recorderGoesOn,
                    releaseStarted,
                    releaseAllowed,
                ),
            buffer =
                ConversationDictationAudioChunkBuffer(
                    sessionId = 2L,
                    chunkBytes = RECORDED.size,
                    maxBufferedBytes = RECORDED.size * phrases,
                ),
            pipeWriter = { _, source, offset, length ->
                heard.write(source, offset, length)
                length
            },
        )

    /**
     * Delivers [RECORDED] [phrases] times and then fails, or goes on until the buffer is full. While [goesOn] is
     * closed it holds the next read, which then brings only silence.
     */
    private class EndingRecorder(
        private val phrases: Int,
        private val fails: Boolean,
        override val silenced: Boolean,
        private val goesOn: CountDownLatch,
        private val releaseStarted: CountDownLatch,
        private val releaseAllowed: CountDownLatch,
    ) : ConversationDictationAudioCaptureDevice {
        private var delivered = 0
        override val initialized = true
        override val recording = true

        override fun start() = Unit

        override fun read(
            target: ShortArray,
            waitForSamples: Boolean,
        ): Int {
            // The first read always delivers, so a Send right after the start still has something to recognize.
            if (!waitForSamples && delivered > 0) return 0
            if (delivered == phrases && (goesOn.count > 0L || silenced)) {
                goesOn.await()
                target.fill(0)
                return target.size
            }
            if (delivered == phrases && fails) return -1
            delivered = minOf(delivered + 1, phrases)
            target.fill(LOUD, 0, RECORDED.size / 2)
            return RECORDED.size / 2
        }

        override fun stop() = Unit

        override fun release() {
            releaseStarted.countDown()
            releaseAllowed.await()
        }
    }

    protected companion object {
        const val LOUD: Short = 0x4000

        /** The wait before a recording asks a failed service again for the first time. */
        const val FIRST_RETRY_MILLIS = 500L

        /** The PCM of one read. */
        val RECORDED = byteArrayOf(0, 0x40, 0, 0x40)
    }
}
